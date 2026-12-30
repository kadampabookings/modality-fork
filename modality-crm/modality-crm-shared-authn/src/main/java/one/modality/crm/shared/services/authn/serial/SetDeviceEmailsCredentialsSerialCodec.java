package one.modality.crm.shared.services.authn.serial;

import dev.webfx.platform.ast.AstObject;
import dev.webfx.platform.ast.ReadOnlyAstObject;
import dev.webfx.stack.com.serial.spi.impl.SerialCodecBase;
import one.modality.crm.shared.services.authn.SetDeviceEmailsCredentials;

/**
 * @author Claude Code
 */
public final class SetDeviceEmailsCredentialsSerialCodec extends SerialCodecBase<SetDeviceEmailsCredentials> {

    private static final String CODEC_ID = "SetDeviceEmailsCredentials";
    private static final String ACCOUNT_ID_KEY = "accountId";
    private static final String ENABLED_KEY = "enabled";

    public SetDeviceEmailsCredentialsSerialCodec() {
        super(SetDeviceEmailsCredentials.class, CODEC_ID);
    }

    @Override
    public void encode(SetDeviceEmailsCredentials arg, AstObject serial) {
        encodeObject(serial, ACCOUNT_ID_KEY, arg.accountId());
        encodeBoolean(serial, ENABLED_KEY, arg.enabled());
    }

    @Override
    public SetDeviceEmailsCredentials decode(ReadOnlyAstObject serial) {
        return new SetDeviceEmailsCredentials(
            decodeObject(serial, ACCOUNT_ID_KEY),
            decodeBoolean(serial, ENABLED_KEY)
        );
    }
}
