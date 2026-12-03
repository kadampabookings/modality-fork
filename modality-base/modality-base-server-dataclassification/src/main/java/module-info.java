// File managed by WebFX (DO NOT EDIT MANUALLY)

/**
 * 
        Carries classification.tsv: for every table and column in the database, whether it is personal,
        whether it is special category, whether it is a secret, and what the staging anonymiser does to it.
        A library, not a plugin — nothing is plugged in by its presence; a consumer depends on it and asks.

        It lives in a SERVER module on purpose. The file names every column that holds a credential or
        special-category data, which is the last thing to ship to a browser, and a shared module would be
        compiled into both client bundles. No embed-resources either, for the same reason: that element
        exists to carry a resource into the GWT/J2CL output, and this one must never go there. The JVM
        reads it from the classpath, which is what the server-only modality-base-server-dbmigration-plugin
        does with its .sql scripts.

        The anonymiser's SQL is GENERATED from this file by scripts/gdpr-classification/generate.py in the
        aggregate repository, which reads it from here — the same direction as the React domain-model
        mirrors, whose generator lives in the aggregate and reads DomainModel.json from modality-fork.
    
 */
module modality.base.server.dataclassification {

    // Exported packages
    exports one.modality.base.server.services.dataclassification;

    // Resources packages
    opens one.modality.base.server.services.dataclassification;

}