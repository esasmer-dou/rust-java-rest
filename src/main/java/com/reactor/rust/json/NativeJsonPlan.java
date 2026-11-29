package com.reactor.rust.json;

import com.reactor.rust.bridge.NativeBridge;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Objects;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Explicit opt-in for selected flat DTOs; register immutable schemas during startup.
 * No reflection, runtime DTO discovery, floating point, decimal, or nested values.
 * The generated Java writer remains the default and is never replaced by this class.
 *
 * <p>Pack once, then return the managed producer directly for a default 200 JSON
 * response, or wrap it when custom status/headers are needed.
 * It owns a borrowed packet until successful output, failure, or close. Output
 * retry re-encodes only the packet and never invokes the packing callback again.
 * Input/output buffers are never retained by Rust. Invalid Unicode is unsupported
 * rather than silently changing the Java writer's malformed-surrogate behavior.</p>
 */
public final class NativeJsonPlan {
    public static final int MAX_PLANS = 32;
    public static final int MAX_FIELDS = 16;
    public static final int MAX_NAME_BYTES = 128;
    public static final int MAX_PACKET_BYTES = 16 * 1024;
    public static final int MAX_IN_FLIGHT_PACKETS = 32;
    private static final byte VERSION = 1;

    public enum Kind {
        INT(1), LONG(2), BOOLEAN(3), STRING(4), NULL(5);

        private final int code;
        Kind(int code) { this.code = code; }
    }

    public record Field(String name, Kind kind) {
        public Field {
            Objects.requireNonNull(name, "field name");
            Objects.requireNonNull(kind, "field kind");
            if (name.isEmpty() || name.length() > MAX_NAME_BYTES) {
                throw new IllegalArgumentException("Field name requires 1 to 128 UTF-8 bytes");
            }
            validateUnicode(name);
            int length = name.getBytes(StandardCharsets.UTF_8).length;
            if (length == 0 || length > MAX_NAME_BYTES) {
                throw new IllegalArgumentException("Field name requires 1 to 128 UTF-8 bytes");
            }
        }
    }

    @FunctionalInterface
    interface Encoder {
        int write(int id, ByteBuffer packet, int length, ByteBuffer output, int offset, int limit);
    }

    @FunctionalInterface
    public interface PacketConsumer {
        void accept(int planId, ByteBuffer packet, int length);
    }

    private final Field[] fields;
    private final int id;
    private final Encoder encoder;
    private final boolean nativeStrings;
    private final boolean longStringTuple;

    // Package-private encoder seam keeps packet/ownership tests independent of library loading.
    NativeJsonPlan(Field[] fields, int id, Encoder encoder) {
        this(fields, id, encoder, false);
    }

    private NativeJsonPlan(Field[] fields, int id, Encoder encoder, boolean nativeStrings) {
        this.fields = validateFields(fields);
        if (id <= 0) throw new IllegalArgumentException("Native JSON plan id must be positive");
        this.id = id;
        this.encoder = Objects.requireNonNull(encoder, "encoder");
        this.nativeStrings = nativeStrings;
        boolean tuple = this.fields[0].kind() == Kind.LONG;
        for (int i = 1; i < this.fields.length; i++) tuple &= this.fields[i].kind() == Kind.STRING;
        this.longStringTuple = tuple;
    }

    public static NativeJsonPlan register(Field... fields) {
        Field[] checked = validateFields(fields);
        ByteBuffer schema = ByteBuffer.allocateDirect(2 + MAX_FIELDS * (3 + MAX_NAME_BYTES))
                .order(ByteOrder.LITTLE_ENDIAN);
        schema.put(VERSION).put((byte) checked.length);
        for (Field field : checked) {
            byte[] name = field.name().getBytes(StandardCharsets.UTF_8);
            schema.put((byte) field.kind().code).putShort((short) name.length).put(name);
        }
        try {
            if (NativeBridge.nativeJsonPlanVersion() != VERSION) {
                throw new IllegalStateException("Unsupported native JSON plan version; JNI plan v1 required");
            }
            int id = NativeBridge.nativeRegisterJsonPlan(schema, schema.position());
            return new NativeJsonPlan(checked, id, NativeBridge::nativeWriteJsonPlan, StringPacking.AVAILABLE);
        } catch (LinkageError unavailable) {
            throw new IllegalStateException(
                    "Native JSON plan opt-in requires JNI plan v1; use the default Java writer otherwise",
                    unavailable);
        }
    }

    /** Callback executes exactly once. Supply captured values, not deferred business I/O. */
    public Packed pack(Consumer<Values> producer) {
        Objects.requireNonNull(producer, "producer");
        PacketPool.Slot slot = PacketPool.acquire();
        boolean transferred = false;
        try {
            int length = fillPacket(slot, producer);
            Packed packed = new Packed(id, slot, length, encoder);
            transferred = true;
            return packed;
        } finally {
            if (!transferred) PacketPool.release(slot);
        }
    }

    /**
     * Produces and consumes one packet synchronously without allocating a {@link Packed} owner.
     * The producer runs once; its Values are closed before the consumer receives a read-only,
     * little-endian direct view at offset zero with capacity/limit equal to the packet length.
     * Neither callback may retain its borrowed argument or hand it to another thread. The
     * consumer must finish using the view before returning; asynchronous retention is unsupported.
     * Reentrant calls borrow separate packets within the same global cap. Every exit returns
     * the lease, including failure or cancellation; callbacks are never replayed.
     */
    public void withPacket(Consumer<Values> producer, PacketConsumer consumer) {
        Objects.requireNonNull(producer, "producer");
        Objects.requireNonNull(consumer, "consumer");
        PacketPool.Slot slot = PacketPool.acquire();
        try {
            int length = fillPacket(slot, producer);
            slot.consume(id, length, consumer);
        } finally {
            PacketPool.release(slot);
        }
    }

    /**
     * Borrows a packet for a LONG followed by STRING fields, without a Values builder or
     * packing callback. The schema is checked at registration; the supplied array must
     * contain exactly the trailing fields, including nulls, and is never retained.
     * Consumption, lease limits and failure cleanup are identical to withPacket(producer, consumer).
     * Matching native runtimes pack the strings in one JNI call; older runtimes preserve
     * scalar packing. Nested objects and all other schemas use the general builder API.
     */
    public void withPacket(long first, String[] strings, PacketConsumer consumer) {
        Objects.requireNonNull(strings, "strings");
        Objects.requireNonNull(consumer, "consumer");
        if (!longStringTuple || strings.length != fields.length - 1) {
            throw new IllegalArgumentException("Tuple packing requires one LONG followed by exactly the supplied STRING fields");
        }
        PacketPool.Slot slot = PacketPool.acquire();
        try {
            int length;
            if (nativeStrings && StringPacking.VERSION >= 2) {
                ByteBuffer packet = slot.writable;
                packet.put(0, VERSION).put(1, (byte) fields.length).put(2, (byte) 1).putLong(3, first);
                length = strings.length == 0 ? 11 : nativePackStrings(packet, 11, strings);
            } else {
                length = fillLegacyTuple(slot, first, strings);
            }
            slot.consume(id, length, consumer);
        } finally {
            PacketPool.release(slot);
        }
    }

    private int fillLegacyTuple(PacketPool.Slot slot, long first, String[] strings) {
        Values values = nativeStrings
                ? new NativeValues(fields, slot.writable) : new JavaValues(fields, slot.writable);
        try {
            values.putLong(first);
            if (strings.length != 0) values.putStrings(strings);
            return values.finish();
        } finally {
            values.packet = null;
        }
    }

    /** Bounded native packet leases, including producers waiting for capacity retry. */
    public static int inFlightPackets() {
        return PacketPool.LEASED.get();
    }

    private int fillPacket(PacketPool.Slot slot, Consumer<Values> producer) {
        Values values = nativeStrings
                ? new NativeValues(fields, slot.writable)
                : new JavaValues(fields, slot.writable);
        try {
            producer.accept(values);
            return values.finish();
        } finally {
            // Escaped builders cannot mutate a borrowed/recycled packet.
            values.packet = null;
        }
    }

    boolean usesNativeStringPacking() { return nativeStrings; }

    private static final class StringPacking {
        private static final int VERSION = version();
        private static final boolean AVAILABLE = VERSION >= 1;

        private static int version() {
            try {
                return nativeStringPackingVersion();
            } catch (UnsatisfiedLinkError unavailable) {
                // Older JNI plan-v1 artifacts keep their existing Java packing path.
                return 0;
            }
        }
    }

    private static native int nativeStringPackingVersion();
    static native int nativePackString(ByteBuffer packet, int offset, String value);
    static native int nativePackStrings(ByteBuffer packet, int offset, String[] values);

    public abstract static sealed class Values permits JavaValues, NativeValues {
        private final Field[] fields;
        private final Thread owner = Thread.currentThread();
        private ByteBuffer packet;
        private int field;
        private int cursor = 2;

        private Values(Field[] fields, ByteBuffer packet) {
            this.fields = fields;
            this.packet = packet;
            packet.put(0, VERSION).put(1, (byte) fields.length);
        }

        public Values putInt(int value) {
            check(Kind.INT, 5);
            packet.put(cursor++, (byte) 1).putInt(cursor, value);
            cursor += Integer.BYTES;
            field++;
            return this;
        }

        public Values putLong(long value) {
            check(Kind.LONG, 9);
            packet.put(cursor++, (byte) 1).putLong(cursor, value);
            cursor += Long.BYTES;
            field++;
            return this;
        }

        public Values putBoolean(boolean value) {
            check(Kind.BOOLEAN, 2);
            packet.put(cursor++, (byte) 1).put(cursor++, (byte) (value ? 1 : 0));
            field++;
            return this;
        }

        public final Values putString(String value) {
            check(Kind.STRING, 1);
            if (value == null) return putNull();
            cursor = writeString(packet, cursor, value);
            field++;
            return this;
        }

        /**
         * Writes consecutive STRING fields from a caller-owned, reusable array.
         * The array is borrowed synchronously, never retained, and is not a varargs allocation.
         * On failure no field is committed; the caller may correct the values and retry.
         */
        public final Values putStrings(String[] values) {
            checkOpen();
            Objects.requireNonNull(values, "values");
            if (values.length == 0 || values.length > fields.length - field) {
                throw new IllegalArgumentException("String batch requires 1 to the remaining native JSON fields");
            }
            for (int i = 0; i < values.length; i++) {
                if (fields[field + i].kind() != Kind.STRING) {
                    throw new IllegalArgumentException("Native JSON field kind mismatch: " + fields[field + i].name());
                }
            }
            cursor = writeStrings(packet, cursor, values);
            field += values.length;
            return this;
        }

        abstract int writeString(ByteBuffer packet, int cursor, String value);

        int writeStrings(ByteBuffer packet, int cursor, String[] values) {
            for (String value : values) {
                if (value == null) {
                    if (cursor >= MAX_PACKET_BYTES) {
                        throw new IllegalArgumentException("Native JSON packet exceeds 16 KiB");
                    }
                    packet.put(cursor++, (byte) 0);
                } else {
                    cursor = writeString(packet, cursor, value);
                }
            }
            return cursor;
        }

        public Values putNull() {
            checkOpen();
            requireSpace(1);
            packet.put(cursor++, (byte) 0);
            field++;
            return this;
        }

        private void check(Kind expected, int bytes) {
            checkOpen();
            if (fields[field].kind() != expected) {
                throw new IllegalArgumentException("Native JSON field kind mismatch: " + fields[field].name());
            }
            requireSpace(bytes);
        }

        private void checkOpen() {
            if (Thread.currentThread() != owner) throw new IllegalStateException("Native JSON packet builder is thread-confined");
            if (packet == null) throw new IllegalStateException("Native JSON packet builder is closed");
            if (field >= fields.length) throw new IllegalArgumentException("Too many native JSON fields");
        }

        private void requireSpace(int bytes) {
            if (bytes > MAX_PACKET_BYTES - cursor) {
                throw new IllegalArgumentException("Native JSON packet exceeds 16 KiB");
            }
        }

        private int finish() {
            if (field != fields.length) throw new IllegalArgumentException("Missing native JSON fields");
            return cursor;
        }
    }

    private static final class NativeValues extends Values {
        private NativeValues(Field[] fields, ByteBuffer packet) { super(fields, packet); }

        @Override int writeString(ByteBuffer packet, int cursor, String value) {
            return nativePackString(packet, cursor, value);
        }

        @Override int writeStrings(ByteBuffer packet, int cursor, String[] values) {
            return StringPacking.VERSION >= 2
                    ? nativePackStrings(packet, cursor, values)
                    : super.writeStrings(packet, cursor, values);
        }
    }

    // Keep the legacy loop outside the native writer's compilation graph.
    private static final class JavaValues extends Values {
        private JavaValues(Field[] fields, ByteBuffer packet) { super(fields, packet); }

        @Override int writeString(ByteBuffer packet, int cursor, String value) {
            if (5 > MAX_PACKET_BYTES - cursor) {
                throw new IllegalArgumentException("Native JSON packet exceeds 16 KiB");
            }
            int length = value.length();
            if (length > (MAX_PACKET_BYTES - cursor - 5) / Character.BYTES) {
                throw new IllegalArgumentException("Native JSON packet exceeds 16 KiB");
            }
            // Commit field state only after validation; partial bytes remain private on failure.
            int writeCursor = cursor + 5;
            for (int i = 0; i < length; i++) {
                char ch = value.charAt(i);
                if (Character.isSurrogate(ch)) {
                    if (!Character.isHighSurrogate(ch) || i + 1 >= length) {
                        throw new IllegalArgumentException("Unpaired surrogate is unsupported by native JSON plans");
                    }
                    char low = value.charAt(++i);
                    if (!Character.isLowSurrogate(low)) {
                        throw new IllegalArgumentException("Unpaired surrogate is unsupported by native JSON plans");
                    }
                    packet.putChar(writeCursor, ch);
                    writeCursor += Character.BYTES;
                    ch = low;
                }
                packet.putChar(writeCursor, ch);
                writeCursor += Character.BYTES;
            }
            packet.put(cursor, (byte) 1).putInt(cursor + 1, length);
            return writeCursor;
        }
    }

    /** Single-response owner. Close on abandoned retry; successful writing closes automatically. */
    public static final class Packed implements ManagedJsonBodyProducer {
        private final int id;
        private final int length;
        private final Encoder encoder;
        private PacketPool.Slot slot;
        private boolean borrowing;

        private Packed(int id, PacketPool.Slot slot, int length, Encoder encoder) {
            this.id = id;
            this.slot = slot;
            this.length = length;
            this.encoder = encoder;
        }

        @Override
        public boolean requiresDirectBuffer() { return true; }

        @Override
        public synchronized int write(ByteBuffer output, int offset) {
            if (borrowing) throw new IllegalStateException("Native JSON packet is borrowed by its callback");
            if (slot == null) throw new IllegalStateException("Native JSON packet is closed");
            try {
                Objects.requireNonNull(output, "output");
                if (!output.isDirect() || output.isReadOnly() || offset < 0) {
                    throw new IllegalArgumentException("Native JSON requires writable direct output and nonnegative offset");
                }
                int result = encoder.write(id, slot.writable, length, output, offset, output.limit());
                if (result == 0 || result == Integer.MIN_VALUE) {
                    throw new IllegalStateException("Invalid native JSON size result");
                }
                if (result > Math.max(0, output.limit() - offset)) {
                    throw new IllegalStateException("Native JSON result exceeds output limit");
                }
                if (result > 0) close();
                return result;
            } catch (RuntimeException | Error failure) {
                close();
                throw failure;
            }
        }

        /**
         * Consumes this packet once, synchronously, without encoding Java JSON. The callback
         * borrows a read-only direct view at offset zero and must not retain it, hand it to
         * another thread, or re-enter this owner. The lease stays live until callback return
         * and closes on success or failure; there is no retry after consumption.
         */
        public synchronized void consumePacket(PacketConsumer consumer) {
            if (borrowing) throw new IllegalStateException("Native JSON packet is already borrowed");
            if (slot == null) throw new IllegalStateException("Native JSON packet is closed");
            borrowing = true;
            try {
                ByteBuffer view = slot.writable.asReadOnlyBuffer();
                view.order(ByteOrder.LITTLE_ENDIAN);
                view.limit(length);
                Objects.requireNonNull(consumer, "consumer").accept(id, view, length);
            } finally {
                borrowing = false;
                releasePacket();
            }
        }

        @Override
        public synchronized void close() {
            if (borrowing) throw new IllegalStateException("Cannot close a borrowed native JSON packet");
            releasePacket();
        }

        private void releasePacket() {
            if (slot != null) {
                PacketPool.Slot owned = slot;
                slot = null;
                PacketPool.release(owned);
            }
        }
    }

    private static Field[] validateFields(Field[] fields) {
        Objects.requireNonNull(fields, "fields");
        if (fields.length == 0 || fields.length > MAX_FIELDS) {
            throw new IllegalArgumentException("Native JSON plans require 1 to 16 fields");
        }
        Field[] checked = fields.clone();
        HashSet<String> names = new HashSet<>();
        for (Field field : checked) {
            Objects.requireNonNull(field, "field");
            if (!names.add(field.name())) throw new IllegalArgumentException("Duplicate native JSON field name");
        }
        return checked;
    }

    private static void validateUnicode(String value) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (Character.isHighSurrogate(ch)) {
                if (++i >= value.length() || !Character.isLowSurrogate(value.charAt(i))) {
                    throw new IllegalArgumentException("Unpaired surrogate is unsupported by native JSON plans");
                }
            } else if (Character.isLowSurrogate(ch)) {
                throw new IllegalArgumentException("Unpaired surrogate is unsupported by native JSON plans");
            }
        }
    }

    // Lazy global cap, not one 16 KiB direct buffer per Java/virtual thread.
    private static final class PacketPool {
        private static Slot idle;
        private static int allocated;
        private static final AtomicInteger LEASED = new AtomicInteger();

        private static final class Slot {
            private final ByteBuffer writable = ByteBuffer.allocateDirect(MAX_PACKET_BYTES);
            // Never exposed or cursor-mutated; each consumer gets its own exact-length slice.
            private final ByteBuffer readOnlyTemplate = writable.asReadOnlyBuffer();
            private Slot next;

            // A slot is exclusively leased; different packets never share this monitor.
            private synchronized void consume(int id, int length, PacketConsumer consumer) {
                ByteBuffer view = readOnlyTemplate.slice(0, length).order(ByteOrder.LITTLE_ENDIAN);
                consumer.accept(id, view, length);
            }
        }

        private static Slot acquire() {
            Slot slot = takeOrReserve();
            if (slot == null) {
                try {
                    slot = new Slot();
                } catch (RuntimeException | Error failure) {
                    cancelReservation();
                    throw failure;
                }
            }
            slot.writable.clear().order(ByteOrder.LITTLE_ENDIAN);
            LEASED.incrementAndGet();
            return slot;
        }

        // Reserve under the monitor; allocate memory and execute callbacks outside it.
        private static synchronized Slot takeOrReserve() {
            Slot slot = idle;
            if (slot != null) {
                idle = slot.next;
                slot.next = null;
            } else {
                if (allocated == MAX_IN_FLIGHT_PACKETS) {
                    throw new RejectedExecutionException("Native JSON packet limit reached (32)");
                }
                allocated++;
            }
            return slot;
        }

        private static synchronized void cancelReservation() {
            allocated--;
        }

        private static void release(Slot slot) {
            slot.writable.clear();
            returnSlot(slot);
            LEASED.decrementAndGet();
        }

        private static synchronized void returnSlot(Slot slot) {
            slot.next = idle;
            idle = slot;
        }
    }
}
