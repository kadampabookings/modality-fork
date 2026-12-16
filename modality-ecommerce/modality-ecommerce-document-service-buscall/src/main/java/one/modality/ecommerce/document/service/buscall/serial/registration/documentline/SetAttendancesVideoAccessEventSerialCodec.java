package one.modality.ecommerce.document.service.buscall.serial.registration.documentline;

import dev.webfx.platform.ast.AstObject;
import dev.webfx.platform.ast.ReadOnlyAstObject;
import one.modality.ecommerce.document.service.buscall.serial.AbstractAttendancesEventSerialCodec;
import one.modality.ecommerce.document.service.events.registration.documentline.SetAttendancesVideoAccessEvent;

/**
 * @author Claude Code
 */
public final class SetAttendancesVideoAccessEventSerialCodec extends AbstractAttendancesEventSerialCodec<SetAttendancesVideoAccessEvent> {

    private static final String CODEC_ID = "SetAttendancesVideoAccessEvent";
    private static final String VIDEO_ACCESS_ENABLED_KEY = "vod"; // same key as AddAttendancesEvent

    public SetAttendancesVideoAccessEventSerialCodec() {
        super(SetAttendancesVideoAccessEvent.class, CODEC_ID);
    }

    @Override
    public void encode(SetAttendancesVideoAccessEvent o, AstObject serial) {
        super.encode(o, serial);
        encodeBoolean(serial, VIDEO_ACCESS_ENABLED_KEY, o.isVideoAccessEnabled());
    }

    @Override
    public SetAttendancesVideoAccessEvent decode(ReadOnlyAstObject serial) {
        return postDecode(new SetAttendancesVideoAccessEvent(
            decodeDocumentPrimaryKey(serial),
            decodeDocumentLinePrimaryKey(serial),
            decodeAttendancesPrimaryKeys(serial),
            decodeBooleanSafe(serial, VIDEO_ACCESS_ENABLED_KEY)
        ), serial);
    }
}
