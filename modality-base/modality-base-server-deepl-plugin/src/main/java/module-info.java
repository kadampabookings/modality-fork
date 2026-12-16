// File managed by WebFX (DO NOT EDIT MANUALLY)

/**
 * Machine translation through DeepL on the authenticated bus, for back-office staff and front-office testers. Replaces the open /rest/deepl routes of webfx-stack-cloud-deepl-server-plugin.
 */
module modality.base.server.deepl.plugin {

    // Direct dependencies modules
    requires modality.crm.server.authn.gateway.shared;
    requires modality.crm.shared.authn;
    requires webfx.platform.async;
    requires webfx.platform.conf;
    requires webfx.platform.console;
    requires webfx.platform.fetch;
    requires webfx.stack.com.bus.call;
    requires webfx.stack.db.query;
    requires webfx.stack.orm.datasourcemodel.service;
    requires webfx.stack.session.state;

    // Exported packages
    exports one.modality.base.server.deepl;

    // Provided services
    provides dev.webfx.stack.com.bus.call.spi.BusCallEndpoint with one.modality.base.server.deepl.DeeplTranslateEndpoint, one.modality.base.server.deepl.DeeplUsageEndpoint;

}