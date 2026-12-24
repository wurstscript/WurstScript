package de.peeeq.wurstscript.intermediatelang;

import de.peeeq.wurstscript.types.WurstType;
import de.peeeq.wurstscript.types.WurstTypeString;

import org.eclipse.jdt.annotation.Nullable;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * A string as Warcraft III has it: a sequence of bytes. {@code StringLength} counts them and
 * {@code SubString} indexes them, so a slice may stop between the bytes of one character. Lua agrees,
 * its strings being byte arrays too.
 * <p>
 * The value is held one char per byte, so every character in it is below 256 and Java's own length
 * and substring already give the game's answers. Text arriving from source or from the host has to be
 * encoded on the way in ({@link #fromText}), and anything leaving the interpreter for a file or a
 * screen decoded on the way out ({@link #text()}). A half character has no text to decode to, which is
 * the point: it keeps its byte until the other half is added back.
 */
public class ILconstString extends ILconstAbstract implements ILconstAddable {

    /** One char per byte, so all chars are < 256. */
    private final String val;

    private final @Nullable ILconstInt objectId;

    private ILconstString(String byteView) {
        this(byteView, null);
    }

    private ILconstString(String byteView, @Nullable ILconstInt objectId) {
        this.val = byteView;
        this.objectId = objectId;
    }

    /** Gamecache keys on pre-1.24 are I2S of class IDs. Only the direct conversion carries identity. */
    public static ILconstString fromInt(ILconstInt value) {
        return new ILconstString(Integer.toString(value.getVal()), value.getReferencedObject() == null ? null : value);
    }

    public @Nullable ILconstInt objectId() {
        return objectId;
    }

    /** Encodes text, which Wurst source and the host both give as UTF-8. */
    public static ILconstString fromText(String text) {
        return new ILconstString(encode(text));
    }

    /** Wraps bytes which are already one per char, as produced by slicing or joining. */
    public static ILconstString ofBytes(String byteView) {
        return new ILconstString(byteView);
    }

    static String encode(String text) {
        return new String(text.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);
    }

    static String decode(String byteView) {
        return new String(byteView.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8);
    }

    /** The bytes, one per char. This is what the string natives count and index. */
    public String getVal() {
        return val;
    }

    /** The text those bytes spell, for anything which leaves the interpreter. */
    public String text() {
        return decode(val);
    }

    /**
     * Whether the bytes spell text at all.
     * <p>
     * Half of a character does not, and it cannot leave the interpreter: it has to become a literal
     * in the generated script, which is written as UTF-8 and escapes nothing numerically, so the byte
     * has no way to be written down. Decoding it anyway turns it into a replacement character, which
     * is three bytes where the interpreter counted one.
     */
    public boolean isText() {
        return encode(decode(val)).equals(val);
    }

    @Override
    public String print() {
        return "\"" + text() + "\"";
    }

    public WurstType getType() {
        return WurstTypeString.instance();
    }

    @Override
    public ILconstAddable add(ILconstAddable other) {
        if (other instanceof ILconstNull) {
            return this;
        }
        return new ILconstString(val + ((ILconstString) other).val);
    }

    @Override
    public boolean isEqualTo(ILconst other) {
        if (other instanceof ILconstString iLconstString) {
            return iLconstString.val.equals(val);
        }
        return false;
    }

    @Override
    public int hashCode() {
        return Objects.hash(val);
    }
}
