package com.reactor.rust.bridge;

import java.nio.ByteBuffer;

/**
 * Thread-local carrier for unboxed parameter reads on generated binary-envelope route dispatch.
 *
 * <p>Owned by the synchronous JNI request scope; callers must never retain references beyond
 * {@link GeneratedRouteInvoker#invokeBinary(Object, BinaryArguments)}.</p>
 */
public final class BinaryArguments {

    private final byte[] buf;
    private final int[] valOff;
    private final int[] valLen;
    private CompiledRouteInvoker invoker;
    private ByteBuffer inBuffer;
    private int bodyOff;
    private int bodyLen;

    BinaryArguments(byte[] buf, int[] valOff, int[] valLen) {
        this.buf = buf;
        this.valOff = valOff;
        this.valLen = valLen;
    }

    void bind(
            CompiledRouteInvoker invoker,
            ByteBuffer inBuffer,
            int bodyOff,
            int bodyLen
    ) {
        this.invoker = invoker;
        this.inBuffer = inBuffer;
        this.bodyOff = bodyOff;
        this.bodyLen = bodyLen;
    }

    void clear() {
        this.invoker = null;
        this.inBuffer = null;
        this.bodyOff = 0;
        this.bodyLen = 0;
    }

    public long longArg(int slot) {
        if (invoker.isDirectLongSlot(slot)) {
            int off = valOff[slot];
            if (off >= 0) {
                int len = valLen[slot];
                if (len > 0) {
                    int i = off;
                    int end = off + len;
                    boolean negative = buf[i] == '-';
                    if (negative) {
                        i++;
                    }
                    int digits = end - i;
                    if (digits > 0 && digits <= 18) {
                        long acc = 0L;
                        while (i < end) {
                            int d = buf[i++] - '0';
                            if (d < 0 || d > 9) {
                                return longArgSlow(slot);
                            }
                            acc = acc * 10L + d;
                        }
                        return negative ? -acc : acc;
                    }
                }
            }
        }
        return longArgSlow(slot);
    }

    private long longArgSlow(int slot) {
        return ((Long) invoker.resolveBinarySlot(
                slot, buf, inBuffer, null, bodyOff, bodyLen, valOff, valLen)).longValue();
    }

    public int intArg(int slot) {
        if (invoker.isDirectIntSlot(slot)) {
            int off = valOff[slot];
            if (off >= 0) {
                int len = valLen[slot];
                if (len > 0) {
                    int i = off;
                    int end = off + len;
                    boolean negative = buf[i] == '-';
                    if (negative) {
                        i++;
                    }
                    int digits = end - i;
                    if (digits > 0 && digits <= 9) {
                        int acc = 0;
                        while (i < end) {
                            int d = buf[i++] - '0';
                            if (d < 0 || d > 9) {
                                return intArgSlow(slot);
                            }
                            acc = acc * 10 + d;
                        }
                        return negative ? -acc : acc;
                    }
                }
            }
        }
        return intArgSlow(slot);
    }

    private int intArgSlow(int slot) {
        return ((Integer) invoker.resolveBinarySlot(
                slot, buf, inBuffer, null, bodyOff, bodyLen, valOff, valLen)).intValue();
    }

    public short shortArg(int slot) {
        if (invoker.isDirectShortSlot(slot)) {
            int off = valOff[slot];
            if (off >= 0) {
                int len = valLen[slot];
                if (len > 0) {
                    int i = off;
                    int end = off + len;
                    boolean negative = buf[i] == '-';
                    if (negative) {
                        i++;
                    }
                    int digits = end - i;
                    if (digits > 0 && digits <= 4) {
                        int acc = 0;
                        while (i < end) {
                            int d = buf[i++] - '0';
                            if (d < 0 || d > 9) {
                                return shortArgSlow(slot);
                            }
                            acc = acc * 10 + d;
                        }
                        return (short) (negative ? -acc : acc);
                    }
                }
            }
        }
        return shortArgSlow(slot);
    }

    private short shortArgSlow(int slot) {
        return ((Short) invoker.resolveBinarySlot(
                slot, buf, inBuffer, null, bodyOff, bodyLen, valOff, valLen)).shortValue();
    }

    public boolean booleanArg(int slot) {
        if (invoker.isDirectBooleanSlot(slot)) {
            int off = valOff[slot];
            if (off >= 0) {
                int len = valLen[slot];
                if (len == 4
                        && (buf[off] | 0x20) == 't'
                        && (buf[off + 1] | 0x20) == 'r'
                        && (buf[off + 2] | 0x20) == 'u'
                        && (buf[off + 3] | 0x20) == 'e') {
                    return true;
                }
                if (len == 5
                        && (buf[off] | 0x20) == 'f'
                        && (buf[off + 1] | 0x20) == 'a'
                        && (buf[off + 2] | 0x20) == 'l'
                        && (buf[off + 3] | 0x20) == 's'
                        && (buf[off + 4] | 0x20) == 'e') {
                    return false;
                }
            }
        }
        return booleanArgSlow(slot);
    }

    private boolean booleanArgSlow(int slot) {
        return ((Boolean) invoker.resolveBinarySlot(
                slot, buf, inBuffer, null, bodyOff, bodyLen, valOff, valLen)).booleanValue();
    }

    public String stringArg(int slot) {
        if (invoker.isDirectStringSlot(slot)) {
            int off = valOff[slot];
            if (off >= 0) {
                return CompiledRouteInvoker.decodeUtf8Fast(buf, off, valLen[slot]);
            }
        }
        return stringArgSlow(slot);
    }

    private String stringArgSlow(int slot) {
        return (String) invoker.resolveBinarySlot(
                slot, buf, inBuffer, null, bodyOff, bodyLen, valOff, valLen);
    }

    public Object objectArg(int slot) {
        return invoker.resolveBinarySlot(
                slot, buf, inBuffer, null, bodyOff, bodyLen, valOff, valLen);
    }
}
