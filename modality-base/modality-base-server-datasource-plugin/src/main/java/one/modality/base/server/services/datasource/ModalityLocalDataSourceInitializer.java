package one.modality.base.server.services.datasource;

import dev.webfx.platform.boot.ApplicationReadiness;
import dev.webfx.platform.boot.spi.ApplicationJob;
import dev.webfx.platform.conf.Config;
import dev.webfx.platform.conf.ConfigLoader;
import dev.webfx.stack.db.datasource.ConnectionDetails;
import dev.webfx.stack.db.datasource.RestrictedReadConnection;
import dev.webfx.stack.db.query.RestrictedReadRoleCheck;
import dev.webfx.stack.db.datasource.DBMS;
import dev.webfx.stack.db.datasource.DatabaseSslMode;
import dev.webfx.stack.db.datasource.spi.simple.SimpleLocalDataSource;
import dev.webfx.stack.db.query.QueryArgumentBuilder;
import dev.webfx.stack.db.query.QueryService;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;

/**
 * @author Bruno Salmon
 */
public class ModalityLocalDataSourceInitializer implements ApplicationJob {

    private final static String CONFIG_PATH = "modality.base.server.datasource";

    @Override
    public void onInit() {
        // Hold /health at 503 — and thus block the CodeDeploy blue/green swap — until the datasource is not
        // merely reachable but WARM (its connection pool + query path can serve a client query fast).
        // Registered synchronously, before the async config load, so the gate is pending from the earliest
        // point. Without it, green's /health can go ready while its pool is still cold, so the swap cuts
        // traffic to a task whose first WebSocket/auth query stalls ~20s — the post-deploy "white page".
        Runnable markReady = ApplicationReadiness.registerPendingReadinessGate("db-warmup");

        // 1) Configuring the database connection
        ConfigLoader.onConfigLoaded(CONFIG_PATH, config -> {

            if (config == null) {
                log("❌ No configuration found for Modality datasource (check " + CONFIG_PATH + ")");
                markReady.run(); // nothing to warm — don't hold readiness (the DB-migration gate covers a broken DB)
                return;
            }

            // TLS: how the connections check who the database server is (DatabaseSslMode). An unusable CA file is
            // dropped here, after saying why, because Vert.x does not fail on one - the connection attempt hangs -
            // whereas with no CA file at all it refuses a verify mode at once (see logSslSettings()).
            DatabaseSslMode sslMode = getSslMode(config);
            String sslRootCert = getNonBlankString(config, "sslRootCert");
            String caFileProblem = sslMode.verifiesCertificate() ? caFileProblem(sslRootCert) : null;
            ConnectionDetails connectionDetails = new ConnectionDetails(
                    config.getString("host"),
                    config.getInteger("port", -1),
                    config.getString("filePath"),
                    config.getString("databaseName"),
                    config.getString("url"),
                    config.getString("username"),
                    config.getString("password"),
                    // Max parallel read/write connections (-1 = provider default); tunable per environment
                    // because the read pool is the throughput bottleneck during a deploy reconnection stampede
                    getPositiveIntegerOrDefault(config, "queryPoolSize"),
                    getPositiveIntegerOrDefault(config, "submitPoolSize"),
                    sslMode,
                    caFileProblem == null ? sslRootCert : null
            );
            logSslSettings(connectionDetails, sslRootCert, caFileProblem);

            Object dataSourceId = ModalityLocalDataSourceProvider.getModalityDataSourceId();
            DBMS dbms = DBMS.POSTGRES;
            ModalityLocalDataSourceProvider.setModalityDataSource(new SimpleLocalDataSource(dataSourceId, dbms, connectionDetails));

            // 1b) The restricted-read role's own login, where one is configured: the same database, as a role
            //     that may read a short list of columns and nothing else (see RestrictedReadConnection, and
            //     docs/security/no-personal-data-accounts.md in the aggregate). Two keys, read but not declared,
            //     for the reason sslMode gives below, and set only in the override@ file that holds the main
            //     password. Absent, or with either one blank, there is no restricted-read connection: every
            //     query stamped for it fails and no restricted-read session is minted. It never falls back to
            //     the main login, and it is refused when it names the main user.
            String restrictedUser = getNonBlankString(config, "restrictedReadUsername");
            String restrictedPassword = getNonBlankString(config, "restrictedReadPassword");
            if (restrictedUser != null && restrictedPassword != null) {
                if (restrictedUser.equals(connectionDetails.getUsername()))
                    log("❌ restrictedReadUsername names the main database user - ignored; a restricted-read"
                        + " session would read everything");
                else {
                    RestrictedReadConnection.register(new ConnectionDetails(
                        connectionDetails.getHost(), connectionDetails.getPort(), connectionDetails.getFilePath(),
                        connectionDetails.getDatabaseName(), connectionDetails.getUrl(),
                        restrictedUser, restrictedPassword, -1, -1,
                        connectionDetails.getSslMode(), connectionDetails.getSslRootCertPath()));
                    log("Restricted-read connection configured (its role is verified once the lists are declared)");
                    RestrictedReadRoleCheck.verifyWhenBothKnown(dataSourceId);
                }
            }

            // 2) Warm the pool + query path with a trivial query, then release the readiness gate. A cheap
            //    "select 1" (not count(*), which would scan a large table and needlessly delay readiness)
            //    forces the pool's first — most expensive — connection (TLS + auth) so the first real
            //    client query after the swap is fast. On failure we STILL release the gate: a best-effort
            //    warmup must never independently fail a deploy (the DB-migration gate already gates on the
            //    database being reachable), it only shifts when the swap happens.
            QueryService.executeQuery(new QueryArgumentBuilder()
                            .setDataSourceId(dataSourceId)
                            .setStatement("select 1")
                            .build())
                    .onComplete(ar -> {
                        if (ar.succeeded())
                            log("✅ Successfully connected to Modality database (pool warmed — /health ready)");
                        else
                            log("⚠️ Modality database warmup query failed (" + ar.cause() + ") — releasing readiness anyway");
                        markReady.run();
                    });
        });

    }

    // Robust positive-integer read: the CI renders these keys through envsubst, so an unset environment
    // variable produces an EMPTY value (not an absent key), which must fall back to the provider default (-1)
    // rather than break the datasource initialisation.
    private int getPositiveIntegerOrDefault(Config config, String key) {
        try {
            Integer value = config.getInteger(key, -1);
            if (value != null && value > 0)
                return value;
        } catch (RuntimeException e) {
            log("⚠️ Ignoring invalid datasource config value for '" + key + "'");
        }
        return -1;
    }

    // The TLS keys, sslMode and sslRootCert, are read but deliberately not declared in
    // declare@modality.base.server.datasource.properties: a declared key only reaches the server once WebFX has
    // regenerated the executable's merged src-root.json (kbs3/CLAUDE.md, "the webfx update trap"), whereas a key
    // that only an override@ file sets is merged in as it is. Absent, both mean the historical behaviour (prefer).
    // The deployed image sets them in override@modality.base.server.datasource.properties; a developer who wants
    // verification against a real RDS sets them in their own conf override.

    // An sslMode that names no mode is treated as the strictest, verify-full: a typo must never quietly turn
    // certificate checking off. Without a CA file that refuses every connection, which is loud, not silent.
    private DatabaseSslMode getSslMode(Config config) {
        String value = config.getString("sslMode");
        try {
            return DatabaseSslMode.parse(value);
        } catch (IllegalArgumentException e) {
            log("❌ " + e.getMessage() + " - using verify-full, the strictest, rather than guessing");
            return DatabaseSslMode.VERIFY_FULL;
        }
    }

    private static String getNonBlankString(Config config, String key) {
        String value = config.getString(key);
        return value == null || value.isBlank() ? null : value.trim();
    }

    /**
     * Why the CA file cannot be used to check the server's certificate, or null when it can: it must be configured,
     * readable, PEM (Vert.x's PemTrustOptions reads only "-----BEGIN CERTIFICATE-----" blocks - CertificateFactory
     * alone would also accept binary DER or PKCS#7), and hold at least one X.509 certificate. Checked once here
     * because Vert.x checks nothing up front: given a missing, empty or non-PEM file, its connection attempt hangs
     * instead of failing (rehearsed 2026-12-04).
     */
    static String caFileProblem(String path) {
        if (path == null)
            return "no sslRootCert is configured";
        try {
            byte[] content = Files.readAllBytes(Path.of(path));
            if (!new String(content, StandardCharsets.US_ASCII).contains("-----BEGIN CERTIFICATE-----"))
                return "sslRootCert " + path + " is not a PEM certificate file (no BEGIN CERTIFICATE block)";
            if (CertificateFactory.getInstance("X.509").generateCertificates(new ByteArrayInputStream(content)).isEmpty())
                return "sslRootCert " + path + " holds no certificate";
            return null;
        } catch (IOException e) {
            return "sslRootCert " + path + " cannot be read (" + e + ")";
        } catch (CertificateException | RuntimeException e) {
            return "sslRootCert " + path + " holds no readable certificate (" + e.getMessage() + ")";
        }
    }

    // One line saying how the server's identity is checked, and an error for what will make every connection fail,
    // so the cause is in the log before the failed connections are.
    private void logSslSettings(ConnectionDetails cd, String configuredCaPath, String caFileProblem) {
        DatabaseSslMode mode = cd.getSslMode();
        if (mode.verifiesCertificate()) {
            if (caFileProblem != null)
                log("❌ Database sslMode is " + mode.toConfigValue() + " but " + caFileProblem
                    + " - every connection will be refused (never weakened to an unchecked one)");
            else
                log("🔒 Database TLS: " + mode.toConfigValue() + " (server certificate checked against " + configuredCaPath
                    + (mode.verifiesHostName() ? ", host name included)" : ", host name NOT checked)"));
        } else if (isLocalHost(cd.getHost()))
            log("Database TLS: " + mode.toConfigValue() + " (local database, server certificate not checked)");
        else
            log("⚠️ Database TLS: " + mode.toConfigValue() + " - the certificate of " + cd.getHost()
                + " is NOT checked, so a machine in the network path could pose as the database. Set sslMode=verify-full and sslRootCert to the server's CA file.");
    }

    private static boolean isLocalHost(String host) {
        return host == null || host.equals("localhost") || host.startsWith("127.") || host.equals("::1");
    }
}
