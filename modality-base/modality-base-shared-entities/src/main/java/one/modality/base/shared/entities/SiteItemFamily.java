package one.modality.base.shared.entities;

import one.modality.base.shared.entities.markers.EntityHasItemFamily;
import one.modality.base.shared.entities.markers.EntityHasSite;

/**
 * @author Bruno Salmon
 */
public interface SiteItemFamily extends EntityHasSite, EntityHasItemFamily {

    String autoRelease = "autoRelease";

    default void setAutoRelease(Boolean value) {
        setFieldValue(autoRelease, value);
    }

    default Boolean isAutoRelease() {
        return getBooleanFieldValue(autoRelease);
    }
}