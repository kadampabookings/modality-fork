package one.modality.ecommerce.payment.buscall.serial;

import dev.webfx.platform.ast.AstObject;
import dev.webfx.platform.ast.ReadOnlyAstObject;
import dev.webfx.stack.com.serial.spi.impl.SerialCodecBase;
import one.modality.ecommerce.payment.LoadCartBookingsArgument;

/**
 * @author Claude Code
 */
public final class LoadCartBookingsArgumentSerialCodec extends SerialCodecBase<LoadCartBookingsArgument> {

    private static final String CODEC_ID = "LoadCartBookingsArgument";

    private static final String CART_UUID_KEY = "cart";

    public LoadCartBookingsArgumentSerialCodec() {
        super(LoadCartBookingsArgument.class, CODEC_ID);
    }

    @Override
    public void encode(LoadCartBookingsArgument arg, AstObject serial) {
        encodeString(serial, CART_UUID_KEY, arg.cartUuid());
    }

    @Override
    public LoadCartBookingsArgument decode(ReadOnlyAstObject serial) {
        return new LoadCartBookingsArgument(
                decodeString(serial, CART_UUID_KEY)
        );
    }
}
