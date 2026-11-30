package one.modality.crm.shared.services.authn.serial;

import dev.webfx.platform.ast.AstObject;
import dev.webfx.platform.ast.ReadOnlyAstObject;
import dev.webfx.stack.com.serial.spi.impl.SerialCodecBase;
import one.modality.crm.shared.services.authn.ModalityGuestPrincipal;

/**
 * <p>This codec is what puts a guest's cart inside the HMAC-signed identity token: {@code PrincipalToken}
 * encodes the principal through here into the payload it signs, and decodes it from the payload it has
 * verified. A field added here is therefore covered by the signature — and a field NOT added here is
 * silently dropped on every round trip, which for an authorization input would mean a guest losing their
 * scope rather than keeping it.
 *
 * @author Bruno Salmon
 */
public final class ModalityGuestPrincipalSerialCodec extends SerialCodecBase<ModalityGuestPrincipal> {

    private static final String CODEC_ID = "ModalityGuestPrincipal";
    private static final String EMAIL_KEY = "email";
    private static final String CART_UUID_KEY = "cartUuid";

    public ModalityGuestPrincipalSerialCodec() {
        super(ModalityGuestPrincipal.class, CODEC_ID);
    }

    @Override
    public void encode(ModalityGuestPrincipal arg, AstObject serial) {
        encodeString(serial, EMAIL_KEY,  arg.getEmail());
        // Null for a guest admitted without a cart, and absent from the payload then; decodeString gives
        // null back, which is the same guest.
        encodeString(serial, CART_UUID_KEY, arg.getCartUuid());
    }

    @Override
    public ModalityGuestPrincipal decode(ReadOnlyAstObject serial) {
        return new ModalityGuestPrincipal(
                decodeString(serial, EMAIL_KEY),
                decodeString(serial, CART_UUID_KEY)
        );
    }
}
