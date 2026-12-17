package com.reactor.rust.bridge;

import com.reactor.rust.exception.BadRequestException;
import com.reactor.rust.exception.ValidationException;
import com.reactor.rust.util.RequestValueMap;
import com.reactor.rust.util.UrlCodec;
import com.reactor.rust.validation.DTOValidator;
import com.reactor.rust.validation.ValidationResult;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;

/**
 * Startup-compiled invocation plan for annotated handlers.
 *
 * <p>This is not bytecode generation. It removes per-request parameter-type
 * branching by compiling each annotated parameter into a resolver once at startup.
 * Real annotation-processor generated invokers can later replace this SPI without
 * changing handler APIs.</p>
 */
final class CompiledRouteInvoker {

    private static final byte SECTION_PATH = 0;
    private static final byte SECTION_QUERY = 1;
    private static final byte SECTION_HEADER = 2;
    private static final byte SECTION_BODY = 3;
    private static final byte SECTION_OTHER = 4;

    private static final byte PRIM_GENERIC = 0;
    private static final byte PRIM_STRING = 1;
    private static final byte PRIM_INT = 2;
    private static final byte PRIM_LONG = 3;
    private static final byte PRIM_SHORT = 4;
    private static final byte PRIM_BOOLEAN = 5;
    private static final byte PRIM_ENUM = 6;

    private static final byte[] COOKIE_HEADER_UTF8 = "cookie".getBytes(StandardCharsets.UTF_8);
    private static final byte[] EMPTY_BYTES = new byte[0];

    private final MethodHandle handle;
    private final MethodHandle exactHandle;
    private final Object bean;
    private final GeneratedRouteInvoker generatedInvoker;
    private final boolean generatedBinaryArgs;
    private final ArgumentResolver[] resolvers;
    private final boolean binaryFastPath;
    private final byte[][] binaryKeyUtf8;
    private final byte[] binarySection;
    private final byte[] binaryPrimKind;
    private final int[] pathSlots;
    private final int[] querySlots;
    private final int[] headerSlots;
    private final boolean pathSlotsUnique;
    private final boolean querySlotsUnique;
    private final boolean headerSlotsUnique;
    private final boolean hasBodySlot;
    private final boolean singleBodyOnly;

    private CompiledRouteInvoker(
            MethodHandle handle,
            Object bean,
            GeneratedRouteInvoker generatedInvoker,
            ArgumentResolver[] resolvers,
            boolean binaryFastPath,
            byte[][] binaryKeyUtf8,
            byte[] binarySection,
            byte[] binaryPrimKind,
            int[] pathSlots,
            int[] querySlots,
            int[] headerSlots,
            boolean hasBodySlot) {
        this.handle = handle;
        this.exactHandle = generatedInvoker == null ? adaptExactHandle(handle, resolvers.length) : null;
        this.bean = bean;
        this.generatedInvoker = generatedInvoker;
        this.generatedBinaryArgs = generatedInvoker != null && generatedInvoker.supportsBinaryArguments();
        this.resolvers = resolvers;
        this.binaryFastPath = binaryFastPath;
        this.binaryKeyUtf8 = binaryKeyUtf8;
        this.binarySection = binarySection;
        this.binaryPrimKind = binaryPrimKind;
        this.pathSlots = pathSlots;
        this.querySlots = querySlots;
        this.headerSlots = headerSlots;
        this.pathSlotsUnique = areSlotKeysUnique(pathSlots, binaryKeyUtf8);
        this.querySlotsUnique = areSlotKeysUnique(querySlots, binaryKeyUtf8);
        this.headerSlotsUnique = areSlotKeysUnique(headerSlots, binaryKeyUtf8);
        this.hasBodySlot = hasBodySlot;
        this.singleBodyOnly = binaryFastPath
                && resolvers.length == 1
                && hasBodySlot
                && pathSlots == null
                && querySlots == null
                && headerSlots == null;
    }

    static CompiledRouteInvoker compile(
            MethodHandle handle,
            MethodMetadata metadata,
            Object bean,
            GeneratedRouteInvoker generatedInvoker) {
        MethodMetadata.ParamInfo[] infos = metadata.paramInfos;
        ArgumentResolver[] resolvers = new ArgumentResolver[infos.length];
        byte[][] binaryKeyUtf8 = new byte[infos.length][];
        byte[] binarySection = new byte[infos.length];
        byte[] binaryPrimKind = new byte[infos.length];
        boolean binaryFastPath = infos.length >= 1 && infos.length <= 8;
        int pathSlotCount = 0;
        int querySlotCount = 0;
        int headerSlotCount = 0;
        boolean hasBodySlot = false;
        for (int i = 0; i < infos.length; i++) {
            MethodMetadata.ParamInfo info = infos[i];
            resolvers[i] = resolverFor(info, metadata.isAsync);
            switch (info.paramType) {
                case PATH_VARIABLE -> {
                    binarySection[i] = SECTION_PATH;
                    binaryKeyUtf8[i] = info.name.getBytes(StandardCharsets.UTF_8);
                    binaryPrimKind[i] = binaryPrimKindFor(info.type);
                    pathSlotCount++;
                }
                case REQUEST_PARAM -> {
                    binarySection[i] = SECTION_QUERY;
                    binaryKeyUtf8[i] = info.name.getBytes(StandardCharsets.UTF_8);
                    binaryPrimKind[i] = binaryPrimKindFor(info.type);
                    querySlotCount++;
                }
                case HEADER_PARAM -> {
                    binarySection[i] = SECTION_HEADER;
                    binaryKeyUtf8[i] = info.name.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8);
                    binaryPrimKind[i] = binaryPrimKindFor(info.type);
                    headerSlotCount++;
                }
                case COOKIE_VALUE -> {
                    binarySection[i] = SECTION_HEADER;
                    binaryKeyUtf8[i] = COOKIE_HEADER_UTF8;
                    binaryPrimKind[i] = PRIM_GENERIC;
                    headerSlotCount++;
                }
                case REQUEST_BODY -> {
                    binarySection[i] = SECTION_BODY;
                    binaryPrimKind[i] = PRIM_GENERIC;
                    hasBodySlot = true;
                }
                case LEGACY_BUFFER, LEGACY_INT -> {
                    binarySection[i] = SECTION_OTHER;
                    binaryPrimKind[i] = PRIM_GENERIC;
                }
                default -> {
                    binarySection[i] = SECTION_OTHER;
                    binaryPrimKind[i] = PRIM_GENERIC;
                    binaryFastPath = false;
                }
            }
        }
        if (generatedInvoker != null && generatedInvoker.arity() != resolvers.length) {
            throw new IllegalStateException("Generated route invoker arity mismatch");
        }
        int[] pathSlots = collectSectionSlots(binarySection, SECTION_PATH, pathSlotCount);
        int[] querySlots = collectSectionSlots(binarySection, SECTION_QUERY, querySlotCount);
        int[] headerSlots = collectSectionSlots(binarySection, SECTION_HEADER, headerSlotCount);
        return new CompiledRouteInvoker(
                handle,
                bean,
                generatedInvoker,
                resolvers,
                binaryFastPath,
                binaryKeyUtf8,
                binarySection,
                binaryPrimKind,
                pathSlots,
                querySlots,
                headerSlots,
                hasBodySlot);
    }

    private static int[] collectSectionSlots(byte[] sections, byte section, int count) {
        if (count == 0) {
            return null;
        }
        int[] slots = new int[count];
        int p = 0;
        for (int i = 0; i < sections.length; i++) {
            if (sections[i] == section) {
                slots[p++] = i;
            }
        }
        return slots;
    }

    private static boolean areSlotKeysUnique(int[] slots, byte[][] keys) {
        if (slots == null || slots.length <= 1) {
            return true;
        }
        for (int i = 0; i < slots.length; i++) {
            for (int j = i + 1; j < slots.length; j++) {
                if (Arrays.equals(keys[slots[i]], keys[slots[j]])) {
                    return false;
                }
            }
        }
        return true;
    }

    private static byte binaryPrimKindFor(Class<?> type) {
        if (type == String.class) return PRIM_STRING;
        if (type == int.class || type == Integer.class) return PRIM_INT;
        if (type == long.class || type == Long.class) return PRIM_LONG;
        if (type == short.class || type == Short.class) return PRIM_SHORT;
        if (type == boolean.class || type == Boolean.class) return PRIM_BOOLEAN;
        if (type.isEnum()) return PRIM_ENUM;
        return PRIM_GENERIC;
    }

    boolean supportsBinaryFastPath() {
        return binaryFastPath;
    }

    boolean isSingleBodyOnly() {
        return singleBodyOnly;
    }

    Object invokeSingleBinaryBody(ByteBuffer inBuffer, int bodyOff, int bodyLen) throws Throwable {
        Object body = resolveBinaryBody(resolvers[0], EMPTY_BYTES, bodyOff, bodyLen, inBuffer, null);
        return invokeResolved(body);
    }

    boolean hasBodySlot() {
        return hasBodySlot;
    }

    boolean isDirectLongSlot(int slot) {
        return binaryPrimKind[slot] == PRIM_LONG;
    }

    boolean isDirectIntSlot(int slot) {
        return binaryPrimKind[slot] == PRIM_INT;
    }

    boolean isDirectShortSlot(int slot) {
        return binaryPrimKind[slot] == PRIM_SHORT;
    }

    boolean isDirectBooleanSlot(int slot) {
        return binaryPrimKind[slot] == PRIM_BOOLEAN;
    }

    boolean isDirectStringSlot(int slot) {
        return binaryPrimKind[slot] == PRIM_STRING;
    }

    int arity() {
        return resolvers.length;
    }

    boolean usesExactAdapter() {
        return generatedInvoker != null || exactHandle != null;
    }

    boolean usesGeneratedInvoker() {
        return generatedInvoker != null;
    }

    boolean acceptsSingleRawValue() {
        return resolvers.length == 1 && resolvers[0] instanceof SingleValueResolver;
    }

    Object invokeSingleRawValue(String value) throws Throwable {
        if (!acceptsSingleRawValue()) {
            throw new IllegalStateException("Single raw value fast path is not supported for this route");
        }
        SingleValueResolver resolver = (SingleValueResolver) resolvers[0];
        return invokeResolved(resolver.value(value));
    }

    Object invokeInt(int value) throws Throwable {
        return generatedInvoker != null ? generatedInvoker.invokeInt(bean, value) : invokeResolved(value);
    }

    Object invokeLong(long value) throws Throwable {
        return generatedInvoker != null ? generatedInvoker.invokeLong(bean, value) : invokeResolved(value);
    }

    Object invokeBoolean(boolean value) throws Throwable {
        return generatedInvoker != null ? generatedInvoker.invokeBoolean(bean, value) : invokeResolved(value);
    }

    Object invokeDouble(double value) throws Throwable {
        return generatedInvoker != null ? generatedInvoker.invokeDouble(bean, value) : invokeResolved(value);
    }

    Object invokeShort(short value) throws Throwable {
        return generatedInvoker != null ? generatedInvoker.invokeShort(bean, value) : invokeResolved(value);
    }

    Object invoke(byte[] body, RequestValueMap params, RequestValueMap headers) throws Throwable {
        return invoke(body, params, params, headers);
    }

    Object invoke(byte[] body, RequestValueMap params, RequestValueMap queryParams,
            RequestValueMap headers) throws Throwable {
        return switch (resolvers.length) {
            case 0 -> invokeNoArgs();
            case 1 -> invoke1(body, params, queryParams, headers);
            case 2 -> invoke2(body, params, queryParams, headers);
            case 3 -> invoke3(body, params, queryParams, headers);
            case 4 -> invoke4(body, params, queryParams, headers);
            case 5 -> invoke5(body, params, queryParams, headers);
            case 6 -> invoke6(body, params, queryParams, headers);
            case 7 -> invoke7(body, params, queryParams, headers);
            case 8 -> invoke8(body, params, queryParams, headers);
            default -> throw new IllegalStateException("Unsupported annotated parameter count: " + resolvers.length);
        };
    }

    // Keep the array-body dispatch entry compact for OpenJ9 inlining, mirroring invokeDirect1..8.
    private Object invoke1(byte[] body, RequestValueMap params,
            RequestValueMap queryParams, RequestValueMap headers) throws Throwable {
        return invokeResolved(resolvers[0].resolve(body, params, queryParams, headers));
    }

    private Object invoke2(byte[] body, RequestValueMap params,
            RequestValueMap queryParams, RequestValueMap headers) throws Throwable {
        return invokeResolved(
                resolvers[0].resolve(body, params, queryParams, headers),
                resolvers[1].resolve(body, params, queryParams, headers));
    }

    private Object invoke3(byte[] body, RequestValueMap params,
            RequestValueMap queryParams, RequestValueMap headers) throws Throwable {
        return invokeResolved(
                resolvers[0].resolve(body, params, queryParams, headers),
                resolvers[1].resolve(body, params, queryParams, headers),
                resolvers[2].resolve(body, params, queryParams, headers));
    }

    private Object invoke4(byte[] body, RequestValueMap params,
            RequestValueMap queryParams, RequestValueMap headers) throws Throwable {
        return invokeResolved(
                resolvers[0].resolve(body, params, queryParams, headers),
                resolvers[1].resolve(body, params, queryParams, headers),
                resolvers[2].resolve(body, params, queryParams, headers),
                resolvers[3].resolve(body, params, queryParams, headers));
    }

    private Object invoke5(byte[] body, RequestValueMap params,
            RequestValueMap queryParams, RequestValueMap headers) throws Throwable {
        return invokeResolved(
                resolvers[0].resolve(body, params, queryParams, headers),
                resolvers[1].resolve(body, params, queryParams, headers),
                resolvers[2].resolve(body, params, queryParams, headers),
                resolvers[3].resolve(body, params, queryParams, headers),
                resolvers[4].resolve(body, params, queryParams, headers));
    }

    private Object invoke6(byte[] body, RequestValueMap params,
            RequestValueMap queryParams, RequestValueMap headers) throws Throwable {
        return invokeResolved(
                resolvers[0].resolve(body, params, queryParams, headers),
                resolvers[1].resolve(body, params, queryParams, headers),
                resolvers[2].resolve(body, params, queryParams, headers),
                resolvers[3].resolve(body, params, queryParams, headers),
                resolvers[4].resolve(body, params, queryParams, headers),
                resolvers[5].resolve(body, params, queryParams, headers));
    }

    private Object invoke7(byte[] body, RequestValueMap params,
            RequestValueMap queryParams, RequestValueMap headers) throws Throwable {
        return invokeResolved(
                resolvers[0].resolve(body, params, queryParams, headers),
                resolvers[1].resolve(body, params, queryParams, headers),
                resolvers[2].resolve(body, params, queryParams, headers),
                resolvers[3].resolve(body, params, queryParams, headers),
                resolvers[4].resolve(body, params, queryParams, headers),
                resolvers[5].resolve(body, params, queryParams, headers),
                resolvers[6].resolve(body, params, queryParams, headers));
    }

    private Object invoke8(byte[] body, RequestValueMap params,
            RequestValueMap queryParams, RequestValueMap headers) throws Throwable {
        return invokeResolved(
                resolvers[0].resolve(body, params, queryParams, headers),
                resolvers[1].resolve(body, params, queryParams, headers),
                resolvers[2].resolve(body, params, queryParams, headers),
                resolvers[3].resolve(body, params, queryParams, headers),
                resolvers[4].resolve(body, params, queryParams, headers),
                resolvers[5].resolve(body, params, queryParams, headers),
                resolvers[6].resolve(body, params, queryParams, headers),
                resolvers[7].resolve(body, params, queryParams, headers));
    }

    Object invokeDirect(ByteBuffer body, int bodyLen, RequestValueMap params, RequestValueMap headers) throws Throwable {
        return invokeDirect(body, bodyLen, params, params, headers);
    }

    Object invokeDirect(ByteBuffer body, int bodyLen, RequestValueMap params, RequestValueMap queryParams,
            RequestValueMap headers) throws Throwable {
        return switch (resolvers.length) {
            case 0 -> invokeNoArgs();
            case 1 -> invokeDirect1(body, bodyLen, params, queryParams, headers);
            case 2 -> invokeDirect2(body, bodyLen, params, queryParams, headers);
            case 3 -> invokeDirect3(body, bodyLen, params, queryParams, headers);
            case 4 -> invokeDirect4(body, bodyLen, params, queryParams, headers);
            case 5 -> invokeDirect5(body, bodyLen, params, queryParams, headers);
            case 6 -> invokeDirect6(body, bodyLen, params, queryParams, headers);
            case 7 -> invokeDirect7(body, bodyLen, params, queryParams, headers);
            case 8 -> invokeDirect8(body, bodyLen, params, queryParams, headers);
            default -> throw new IllegalStateException("Unsupported annotated parameter count: " + resolvers.length);
        };
    }

    // Keep the direct entry small without retained strategies or request argument arrays.
    private Object invokeDirect1(ByteBuffer body, int bodyLen, RequestValueMap params,
            RequestValueMap queryParams, RequestValueMap headers) throws Throwable {
        return invokeResolved(resolvers[0].resolveDirect(body, bodyLen, params, queryParams, headers));
    }

    private Object invokeDirect2(ByteBuffer body, int bodyLen, RequestValueMap params,
            RequestValueMap queryParams, RequestValueMap headers) throws Throwable {
        return invokeResolved(
                resolvers[0].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[1].resolveDirect(body, bodyLen, params, queryParams, headers));
    }

    private Object invokeDirect3(ByteBuffer body, int bodyLen, RequestValueMap params,
            RequestValueMap queryParams, RequestValueMap headers) throws Throwable {
        return invokeResolved(
                resolvers[0].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[1].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[2].resolveDirect(body, bodyLen, params, queryParams, headers));
    }

    private Object invokeDirect4(ByteBuffer body, int bodyLen, RequestValueMap params,
            RequestValueMap queryParams, RequestValueMap headers) throws Throwable {
        return invokeResolved(
                resolvers[0].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[1].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[2].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[3].resolveDirect(body, bodyLen, params, queryParams, headers));
    }

    private Object invokeDirect5(ByteBuffer body, int bodyLen, RequestValueMap params,
            RequestValueMap queryParams, RequestValueMap headers) throws Throwable {
        return invokeResolved(
                resolvers[0].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[1].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[2].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[3].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[4].resolveDirect(body, bodyLen, params, queryParams, headers));
    }

    private Object invokeDirect6(ByteBuffer body, int bodyLen, RequestValueMap params,
            RequestValueMap queryParams, RequestValueMap headers) throws Throwable {
        return invokeResolved(
                resolvers[0].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[1].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[2].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[3].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[4].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[5].resolveDirect(body, bodyLen, params, queryParams, headers));
    }

    private Object invokeDirect7(ByteBuffer body, int bodyLen, RequestValueMap params,
            RequestValueMap queryParams, RequestValueMap headers) throws Throwable {
        return invokeResolved(
                resolvers[0].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[1].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[2].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[3].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[4].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[5].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[6].resolveDirect(body, bodyLen, params, queryParams, headers));
    }

    private Object invokeDirect8(ByteBuffer body, int bodyLen, RequestValueMap params,
            RequestValueMap queryParams, RequestValueMap headers) throws Throwable {
        return invokeResolved(
                resolvers[0].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[1].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[2].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[3].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[4].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[5].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[6].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[7].resolveDirect(body, bodyLen, params, queryParams, headers));
    }

    Object invokeBinary(byte[] buf, int inLength, ByteBuffer inBuffer, int[] valOff, int[] valLen) throws Throwable {
        return invokeBinary(buf, inLength, inBuffer, valOff, valLen, null, null);
    }

    Object invokeBinary(
            byte[] buf,
            int inLength,
            ByteBuffer inBuffer,
            int[] valOff,
            int[] valLen,
            byte[] bodyScratch,
            BinaryArguments binaryArgs) throws Throwable {
        if (inLength < 10) {
            throw badBinaryEnvelope("Truncated binary request envelope");
        }
        int pathCount = ((buf[0] & 0xFF) << 8) | (buf[1] & 0xFF);
        int queryCount = ((buf[2] & 0xFF) << 8) | (buf[3] & 0xFF);
        int headerCount = ((buf[4] & 0xFF) << 8) | (buf[5] & 0xFF);
        int bodyLen = ((buf[6] & 0xFF) << 24) | ((buf[7] & 0xFF) << 16)
                | ((buf[8] & 0xFF) << 8) | (buf[9] & 0xFF);
        if (bodyLen < 0 || bodyLen > inLength - 10) {
            throw badBinaryEnvelope("Invalid binary request body bounds");
        }
        int metaLimit = inLength - bodyLen;
        int arity = resolvers.length;
        for (int i = 0; i < arity; i++) {
            valOff[i] = -1;
        }
        int cursor = 10;
        if (pathCount > 0 && (pathSlots != null || querySlots != null || headerSlots != null || bodyLen > 0)) {
            cursor = scanBinarySection(buf, cursor, metaLimit, pathCount, pathSlots, pathSlotsUnique, valOff, valLen);
        }
        if (queryCount > 0 && (querySlots != null || headerSlots != null || bodyLen > 0)) {
            cursor = scanBinarySection(buf, cursor, metaLimit, queryCount, querySlots, querySlotsUnique, valOff, valLen);
        }
        if (headerCount > 0 && (headerSlots != null || bodyLen > 0)) {
            cursor = scanBinarySection(buf, cursor, metaLimit, headerCount, headerSlots, headerSlotsUnique, valOff, valLen);
        }
        if (inLength - cursor < bodyLen) {
            throw badBinaryEnvelope("Invalid binary request body bounds");
        }
        if (generatedBinaryArgs && binaryArgs != null) {
            binaryArgs.bind(this, inBuffer, cursor, bodyLen);
            return generatedInvoker.invokeBinary(bean, binaryArgs);
        }
        return invokeBinaryByArity(arity, buf, inBuffer, bodyScratch, cursor, bodyLen, valOff, valLen);
    }

    private Object invokeBinaryByArity(
            int arity,
            byte[] buf,
            ByteBuffer inBuffer,
            byte[] bodyScratch,
            int cursor,
            int bodyLen,
            int[] valOff,
            int[] valLen) throws Throwable {
        return switch (arity) {
            case 1 -> invokeBinary1(buf, inBuffer, bodyScratch, cursor, bodyLen, valOff, valLen);
            case 2 -> invokeBinary2(buf, inBuffer, bodyScratch, cursor, bodyLen, valOff, valLen);
            case 3 -> invokeBinary3(buf, inBuffer, bodyScratch, cursor, bodyLen, valOff, valLen);
            case 4 -> invokeBinary4(buf, inBuffer, bodyScratch, cursor, bodyLen, valOff, valLen);
            case 5 -> invokeBinary5(buf, inBuffer, bodyScratch, cursor, bodyLen, valOff, valLen);
            case 6 -> invokeBinary6(buf, inBuffer, bodyScratch, cursor, bodyLen, valOff, valLen);
            case 7 -> invokeBinary7(buf, inBuffer, bodyScratch, cursor, bodyLen, valOff, valLen);
            case 8 -> invokeBinary8(buf, inBuffer, bodyScratch, cursor, bodyLen, valOff, valLen);
            default -> throw new IllegalStateException("Unsupported binary annotated parameter count: " + arity);
        };
    }

    private static BadRequestException badBinaryEnvelope(String message) {
        return new BadRequestException(message);
    }

    private int scanBinarySection(
            byte[] buf,
            int cursor,
            int limit,
            int count,
            int[] sectionSlots,
            boolean uniqueKeys,
            int[] valOff,
            int[] valLen) {
        for (int i = 0; i < count; i++) {
            if (limit - cursor < 2) {
                throw badBinaryEnvelope("Truncated binary request key length");
            }
            int kLen = ((buf[cursor] & 0xFF) << 8) | (buf[cursor + 1] & 0xFF);
            cursor += 2;
            if (limit - cursor < kLen + 2) {
                throw badBinaryEnvelope("Truncated binary request key");
            }
            int kOff = cursor;
            cursor += kLen;
            int vLen = ((buf[cursor] & 0xFF) << 8) | (buf[cursor + 1] & 0xFF);
            cursor += 2;
            if (limit - cursor < vLen) {
                throw badBinaryEnvelope("Truncated binary request value");
            }
            int vOff = cursor;
            cursor += vLen;
            if (sectionSlots != null) {
                for (int idx = 0; idx < sectionSlots.length; idx++) {
                    int s = sectionSlots[idx];
                    byte[] expected = binaryKeyUtf8[s];
                    if (expected.length == kLen
                            && (kLen == 0 || buf[kOff] == expected[0])
                            && Arrays.equals(buf, kOff, kOff + kLen, expected, 0, kLen)) {
                        valOff[s] = vOff;
                        valLen[s] = vLen;
                        if (uniqueKeys) {
                            break;
                        }
                    }
                }
            }
        }
        return cursor;
    }

    private Object invokeBinary1(byte[] buf, ByteBuffer inBuffer, byte[] bodyScratch, int bodyOff, int bodyLen,
            int[] valOff, int[] valLen) throws Throwable {
        return invokeResolved(resolveBinarySlot(0, buf, inBuffer, bodyScratch, bodyOff, bodyLen, valOff, valLen));
    }

    private Object invokeBinary2(byte[] buf, ByteBuffer inBuffer, byte[] bodyScratch, int bodyOff, int bodyLen,
            int[] valOff, int[] valLen) throws Throwable {
        return invokeResolved(
                resolveBinarySlot(0, buf, inBuffer, bodyScratch, bodyOff, bodyLen, valOff, valLen),
                resolveBinarySlot(1, buf, inBuffer, bodyScratch, bodyOff, bodyLen, valOff, valLen));
    }

    private Object invokeBinary3(byte[] buf, ByteBuffer inBuffer, byte[] bodyScratch, int bodyOff, int bodyLen,
            int[] valOff, int[] valLen) throws Throwable {
        return invokeResolved(
                resolveBinarySlot(0, buf, inBuffer, bodyScratch, bodyOff, bodyLen, valOff, valLen),
                resolveBinarySlot(1, buf, inBuffer, bodyScratch, bodyOff, bodyLen, valOff, valLen),
                resolveBinarySlot(2, buf, inBuffer, bodyScratch, bodyOff, bodyLen, valOff, valLen));
    }

    private Object invokeBinary4(byte[] buf, ByteBuffer inBuffer, byte[] bodyScratch, int bodyOff, int bodyLen,
            int[] valOff, int[] valLen) throws Throwable {
        return invokeResolved(
                resolveBinarySlot(0, buf, inBuffer, bodyScratch, bodyOff, bodyLen, valOff, valLen),
                resolveBinarySlot(1, buf, inBuffer, bodyScratch, bodyOff, bodyLen, valOff, valLen),
                resolveBinarySlot(2, buf, inBuffer, bodyScratch, bodyOff, bodyLen, valOff, valLen),
                resolveBinarySlot(3, buf, inBuffer, bodyScratch, bodyOff, bodyLen, valOff, valLen));
    }

    private Object invokeBinary5(byte[] buf, ByteBuffer inBuffer, byte[] bodyScratch, int bodyOff, int bodyLen,
            int[] valOff, int[] valLen) throws Throwable {
        return invokeResolved(
                resolveBinarySlot(0, buf, inBuffer, bodyScratch, bodyOff, bodyLen, valOff, valLen),
                resolveBinarySlot(1, buf, inBuffer, bodyScratch, bodyOff, bodyLen, valOff, valLen),
                resolveBinarySlot(2, buf, inBuffer, bodyScratch, bodyOff, bodyLen, valOff, valLen),
                resolveBinarySlot(3, buf, inBuffer, bodyScratch, bodyOff, bodyLen, valOff, valLen),
                resolveBinarySlot(4, buf, inBuffer, bodyScratch, bodyOff, bodyLen, valOff, valLen));
    }

    private Object invokeBinary6(byte[] buf, ByteBuffer inBuffer, byte[] bodyScratch, int bodyOff, int bodyLen,
            int[] valOff, int[] valLen) throws Throwable {
        return invokeResolved(
                resolveBinarySlot(0, buf, inBuffer, bodyScratch, bodyOff, bodyLen, valOff, valLen),
                resolveBinarySlot(1, buf, inBuffer, bodyScratch, bodyOff, bodyLen, valOff, valLen),
                resolveBinarySlot(2, buf, inBuffer, bodyScratch, bodyOff, bodyLen, valOff, valLen),
                resolveBinarySlot(3, buf, inBuffer, bodyScratch, bodyOff, bodyLen, valOff, valLen),
                resolveBinarySlot(4, buf, inBuffer, bodyScratch, bodyOff, bodyLen, valOff, valLen),
                resolveBinarySlot(5, buf, inBuffer, bodyScratch, bodyOff, bodyLen, valOff, valLen));
    }

    private Object invokeBinary7(byte[] buf, ByteBuffer inBuffer, byte[] bodyScratch, int bodyOff, int bodyLen,
            int[] valOff, int[] valLen) throws Throwable {
        return invokeResolved(
                resolveBinarySlot(0, buf, inBuffer, bodyScratch, bodyOff, bodyLen, valOff, valLen),
                resolveBinarySlot(1, buf, inBuffer, bodyScratch, bodyOff, bodyLen, valOff, valLen),
                resolveBinarySlot(2, buf, inBuffer, bodyScratch, bodyOff, bodyLen, valOff, valLen),
                resolveBinarySlot(3, buf, inBuffer, bodyScratch, bodyOff, bodyLen, valOff, valLen),
                resolveBinarySlot(4, buf, inBuffer, bodyScratch, bodyOff, bodyLen, valOff, valLen),
                resolveBinarySlot(5, buf, inBuffer, bodyScratch, bodyOff, bodyLen, valOff, valLen),
                resolveBinarySlot(6, buf, inBuffer, bodyScratch, bodyOff, bodyLen, valOff, valLen));
    }

    private Object invokeBinary8(byte[] buf, ByteBuffer inBuffer, byte[] bodyScratch, int bodyOff, int bodyLen,
            int[] valOff, int[] valLen) throws Throwable {
        return invokeResolved(
                resolveBinarySlot(0, buf, inBuffer, bodyScratch, bodyOff, bodyLen, valOff, valLen),
                resolveBinarySlot(1, buf, inBuffer, bodyScratch, bodyOff, bodyLen, valOff, valLen),
                resolveBinarySlot(2, buf, inBuffer, bodyScratch, bodyOff, bodyLen, valOff, valLen),
                resolveBinarySlot(3, buf, inBuffer, bodyScratch, bodyOff, bodyLen, valOff, valLen),
                resolveBinarySlot(4, buf, inBuffer, bodyScratch, bodyOff, bodyLen, valOff, valLen),
                resolveBinarySlot(5, buf, inBuffer, bodyScratch, bodyOff, bodyLen, valOff, valLen),
                resolveBinarySlot(6, buf, inBuffer, bodyScratch, bodyOff, bodyLen, valOff, valLen),
                resolveBinarySlot(7, buf, inBuffer, bodyScratch, bodyOff, bodyLen, valOff, valLen));
    }

    Object resolveBinarySlot(
            int slot,
            byte[] buf,
            ByteBuffer inBuffer,
            byte[] bodyScratch,
            int bodyOff,
            int bodyLen,
            int[] valOff,
            int[] valLen) {
        byte section = binarySection[slot];
        if (section == SECTION_BODY) {
            return resolveBinaryBody(resolvers[slot], buf, bodyOff, bodyLen, inBuffer, bodyScratch);
        }
        if (section == SECTION_OTHER) {
            return resolvers[slot].resolve(EMPTY_BYTES, null, null, null);
        }
        int off = valOff[slot];
        if (off < 0) {
            return ((SingleValueResolver) resolvers[slot]).value(null);
        }
        int len = valLen[slot];
        return switch (binaryPrimKind[slot]) {
            case PRIM_STRING -> decodeUtf8Fast(buf, off, len);
            case PRIM_LONG -> parseAsciiLongOrFallback(slot, buf, off, len);
            case PRIM_INT -> parseAsciiIntOrFallback(slot, buf, off, len);
            case PRIM_SHORT -> parseAsciiShortOrFallback(slot, buf, off, len);
            case PRIM_BOOLEAN -> parseAsciiBooleanOrFallback(slot, buf, off, len);
            case PRIM_ENUM -> parseBinaryEnumOrFallback(slot, buf, off, len);
            default -> resolveBinaryFallback(slot, buf, off, len);
        };
    }

    private Object parseBinaryEnumOrFallback(int slot, byte[] buf, int off, int len) {
        EnumConverter converter = ((SingleValueResolver) resolvers[slot]).enumConverter();
        if (converter != null) {
            Enum<?> matched = converter.matchAsciiIgnoreCase(buf, off, len);
            if (matched != null) {
                return matched;
            }
        }
        return resolveBinaryFallback(slot, buf, off, len);
    }

    private Object resolveBinaryFallback(int slot, byte[] buf, int off, int len) {
        return ((SingleValueResolver) resolvers[slot]).value(decodeUtf8Fast(buf, off, len));
    }

    private static Object resolveBinaryBody(
            ArgumentResolver resolver,
            byte[] buf,
            int bodyOff,
            int bodyLen,
            ByteBuffer inBuffer,
            byte[] bodyScratch) {
        if (resolver instanceof BodyResolver bodyResolver) {
            return bodyResolver.resolveBinary(buf, bodyOff, bodyLen, inBuffer, bodyScratch);
        }
        if (resolver instanceof ValidatingBodyResolver validating) {
            return validating.resolveBinary(buf, bodyOff, bodyLen, inBuffer, bodyScratch);
        }
        return resolver.resolve(
                bodyLen == 0 ? EMPTY_BYTES : Arrays.copyOfRange(buf, bodyOff, bodyOff + bodyLen),
                null, null, null);
    }

    @SuppressWarnings("deprecation")
    static String decodeUtf8Fast(byte[] buf, int off, int len) {
        if (len == 0) {
            return "";
        }
        int end = off + len;
        for (int i = off; i < end; i++) {
            if (buf[i] < 0) {
                return decodeUtf8Slow(buf, off, len);
            }
        }
        return new String(buf, 0, off, len);
    }

    private static String decodeUtf8Slow(byte[] buf, int off, int len) {
        return new String(buf, off, len, StandardCharsets.UTF_8);
    }

    private Object parseAsciiLongOrFallback(int slot, byte[] buf, int off, int len) {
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
                        return resolveBinaryFallback(slot, buf, off, len);
                    }
                    acc = acc * 10L + d;
                }
                return negative ? -acc : acc;
            }
        }
        return resolveBinaryFallback(slot, buf, off, len);
    }

    private Object parseAsciiIntOrFallback(int slot, byte[] buf, int off, int len) {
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
                        return resolveBinaryFallback(slot, buf, off, len);
                    }
                    acc = acc * 10 + d;
                }
                return negative ? -acc : acc;
            }
        }
        return resolveBinaryFallback(slot, buf, off, len);
    }

    private Object parseAsciiShortOrFallback(int slot, byte[] buf, int off, int len) {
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
                        return resolveBinaryFallback(slot, buf, off, len);
                    }
                    acc = acc * 10 + d;
                }
                return (short) (negative ? -acc : acc);
            }
        }
        return resolveBinaryFallback(slot, buf, off, len);
    }

    private Object parseAsciiBooleanOrFallback(int slot, byte[] buf, int off, int len) {
        if (len == 4
                && (buf[off] | 0x20) == 't'
                && (buf[off + 1] | 0x20) == 'r'
                && (buf[off + 2] | 0x20) == 'u'
                && (buf[off + 3] | 0x20) == 'e') {
            return Boolean.TRUE;
        }
        if (len == 5
                && (buf[off] | 0x20) == 'f'
                && (buf[off + 1] | 0x20) == 'a'
                && (buf[off + 2] | 0x20) == 'l'
                && (buf[off + 3] | 0x20) == 's'
                && (buf[off + 4] | 0x20) == 'e') {
            return Boolean.FALSE;
        }
        return resolveBinaryFallback(slot, buf, off, len);
    }

    Object invokeNoArgs() throws Throwable {
        if (resolvers.length != 0) {
            throw new IllegalStateException("No-argument invocation requires a zero-argument route");
        }
        if (generatedInvoker != null) {
            return generatedInvoker.invoke0(bean);
        }
        if (exactHandle != null) {
            return (Object) exactHandle.invokeExact();
        }
        return handle.invoke();
    }

    private Object invokeResolved(Object arg0) throws Throwable {
        if (generatedInvoker != null) {
            return generatedInvoker.invoke1(bean, arg0);
        }
        if (exactHandle != null) {
            return (Object) exactHandle.invokeExact(arg0);
        }
        return handle.invoke(arg0);
    }

    private Object invokeResolved(Object arg0, Object arg1) throws Throwable {
        if (generatedInvoker != null) {
            return generatedInvoker.invoke2(bean, arg0, arg1);
        }
        if (exactHandle != null) {
            return (Object) exactHandle.invokeExact(arg0, arg1);
        }
        return handle.invoke(arg0, arg1);
    }

    private Object invokeResolved(Object arg0, Object arg1, Object arg2) throws Throwable {
        if (generatedInvoker != null) {
            return generatedInvoker.invoke3(bean, arg0, arg1, arg2);
        }
        if (exactHandle != null) {
            return (Object) exactHandle.invokeExact(arg0, arg1, arg2);
        }
        return handle.invoke(arg0, arg1, arg2);
    }

    private Object invokeResolved(Object arg0, Object arg1, Object arg2, Object arg3) throws Throwable {
        if (generatedInvoker != null) {
            return generatedInvoker.invoke4(bean, arg0, arg1, arg2, arg3);
        }
        if (exactHandle != null) {
            return (Object) exactHandle.invokeExact(arg0, arg1, arg2, arg3);
        }
        return handle.invoke(arg0, arg1, arg2, arg3);
    }

    private Object invokeResolved(Object arg0, Object arg1, Object arg2, Object arg3, Object arg4) throws Throwable {
        if (generatedInvoker != null) {
            return generatedInvoker.invoke5(bean, arg0, arg1, arg2, arg3, arg4);
        }
        if (exactHandle != null) {
            return (Object) exactHandle.invokeExact(arg0, arg1, arg2, arg3, arg4);
        }
        return handle.invoke(arg0, arg1, arg2, arg3, arg4);
    }

    private Object invokeResolved(
            Object arg0,
            Object arg1,
            Object arg2,
            Object arg3,
            Object arg4,
            Object arg5
    ) throws Throwable {
        if (generatedInvoker != null) {
            return generatedInvoker.invoke6(bean, arg0, arg1, arg2, arg3, arg4, arg5);
        }
        if (exactHandle != null) {
            return (Object) exactHandle.invokeExact(arg0, arg1, arg2, arg3, arg4, arg5);
        }
        return handle.invoke(arg0, arg1, arg2, arg3, arg4, arg5);
    }

    private Object invokeResolved(
            Object arg0,
            Object arg1,
            Object arg2,
            Object arg3,
            Object arg4,
            Object arg5,
            Object arg6
    ) throws Throwable {
        if (generatedInvoker != null) {
            return generatedInvoker.invoke7(bean, arg0, arg1, arg2, arg3, arg4, arg5, arg6);
        }
        if (exactHandle != null) {
            return (Object) exactHandle.invokeExact(arg0, arg1, arg2, arg3, arg4, arg5, arg6);
        }
        return handle.invoke(arg0, arg1, arg2, arg3, arg4, arg5, arg6);
    }

    private Object invokeResolved(
            Object arg0,
            Object arg1,
            Object arg2,
            Object arg3,
            Object arg4,
            Object arg5,
            Object arg6,
            Object arg7
    ) throws Throwable {
        if (generatedInvoker != null) {
            return generatedInvoker.invoke8(bean, arg0, arg1, arg2, arg3, arg4, arg5, arg6, arg7);
        }
        if (exactHandle != null) {
            return (Object) exactHandle.invokeExact(arg0, arg1, arg2, arg3, arg4, arg5, arg6, arg7);
        }
        return handle.invoke(arg0, arg1, arg2, arg3, arg4, arg5, arg6, arg7);
    }

    private static MethodHandle adaptExactHandle(MethodHandle handle, int arity) {
        try {
            Class<?>[] params = new Class<?>[arity];
            for (int i = 0; i < arity; i++) {
                params[i] = Object.class;
            }
            return handle.asType(MethodType.methodType(Object.class, params));
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static ArgumentResolver resolverFor(MethodMetadata.ParamInfo info, boolean asynchronous) {
        return switch (info.paramType) {
            case PATH_VARIABLE ->
                    new ParamResolver(info.name, converterFor(info.type), info.defaultValue, info.required, false);
            case REQUEST_PARAM ->
                    new ParamResolver(info.name, converterFor(info.type), info.defaultValue, info.required, true);
            case HEADER_PARAM ->
                    new HeaderResolver(
                            info.name.toLowerCase(Locale.ROOT),
                            converterFor(info.type),
                            info.defaultValue,
                            info.required
                    );
            case COOKIE_VALUE ->
                    new CookieResolver(info.name, converterFor(info.type), info.defaultValue, info.required);
            case REQUEST_BODY -> {
                    BodyResolver bodyResolver = new BodyResolver(
                            info.type, info.required, info.maxRetainedBytes, !asynchronous,
                            (info.type != byte[].class && info.type != ByteBuffer.class)
                                    ? com.reactor.rust.json.DslJsonService.findReader(info.type)
                                    : null);
                    yield info.validate
                            ? new ValidatingBodyResolver(
                                    bodyResolver,
                                    info.type,
                                    com.reactor.rust.validation.GeneratedValidators.findValidator(info.type))
                            : bodyResolver;
            }
            case LEGACY_BUFFER -> NullResolver.INSTANCE;
            case LEGACY_INT -> ZeroIntResolver.INSTANCE;
            default -> NullResolver.INSTANCE;
        };
    }

    private interface ArgumentResolver {
        Object resolve(byte[] body, RequestValueMap params, RequestValueMap headers);

        Object resolveDirect(ByteBuffer body, int bodyLen, RequestValueMap params, RequestValueMap headers);

        default Object resolve(byte[] body, RequestValueMap params, RequestValueMap queryParams,
                RequestValueMap headers) {
            return resolve(body, params, headers);
        }

        default Object resolveDirect(ByteBuffer body, int bodyLen, RequestValueMap params,
                RequestValueMap queryParams, RequestValueMap headers) {
            return resolveDirect(body, bodyLen, params, headers);
        }
    }

    private interface SingleValueResolver {
        Object value(String rawValue);

        default EnumConverter enumConverter() {
            return null;
        }
    }

    private interface ValueConverter {
        Object convert(String value);
    }

    private record ParamResolver(
            String name, ValueConverter converter, String defaultValue, boolean required, boolean query)
            implements ArgumentResolver, SingleValueResolver {
        @Override
        public Object resolve(byte[] body, RequestValueMap params, RequestValueMap queryParams,
                RequestValueMap headers) {
            return value(query ? queryParams : params);
        }

        @Override
        public Object resolveDirect(ByteBuffer body, int bodyLen, RequestValueMap params,
                RequestValueMap queryParams, RequestValueMap headers) {
            return value(query ? queryParams : params);
        }

        @Override
        public Object resolve(byte[] body, RequestValueMap params, RequestValueMap headers) {
            return value(params);
        }

        @Override
        public Object resolveDirect(ByteBuffer body, int bodyLen, RequestValueMap params, RequestValueMap headers) {
            return value(params);
        }

        private Object value(RequestValueMap params) {
            String value = params.get(name);
            if (value == null && defaultValue != null) {
                value = defaultValue;
            }
            if (value == null && required) {
                throw new BadRequestException("Parameter '" + name + "' is required");
            }
            return converter.convert(value);
        }

        @Override
        public Object value(String rawValue) {
            String value = rawValue;
            if (value == null && defaultValue != null) {
                value = defaultValue;
            }
            if (value == null && required) {
                throw new BadRequestException("Parameter '" + name + "' is required");
            }
            return converter.convert(value);
        }

        @Override
        public EnumConverter enumConverter() {
            return converter instanceof EnumConverter ec ? ec : null;
        }
    }

    private record HeaderResolver(String name, ValueConverter converter, String defaultValue, boolean required)
            implements ArgumentResolver, SingleValueResolver {
        @Override
        public Object resolve(byte[] body, RequestValueMap params, RequestValueMap queryParams,
                RequestValueMap headers) {
            return value(headers);
        }

        @Override
        public Object resolveDirect(ByteBuffer body, int bodyLen, RequestValueMap params,
                RequestValueMap queryParams, RequestValueMap headers) {
            return value(headers);
        }

        @Override
        public Object resolve(byte[] body, RequestValueMap params, RequestValueMap headers) {
            return value(headers);
        }

        @Override
        public Object resolveDirect(ByteBuffer body, int bodyLen, RequestValueMap params, RequestValueMap headers) {
            return value(headers);
        }

        private Object value(RequestValueMap headers) {
            String value = headers.get(name);
            if (value == null && defaultValue != null) {
                value = defaultValue;
            }
            if (value == null && required) {
                throw new BadRequestException("Header '" + name + "' is required");
            }
            return converter.convert(value);
        }

        @Override
        public Object value(String rawValue) {
            String value = rawValue;
            if (value == null && defaultValue != null) {
                value = defaultValue;
            }
            if (value == null && required) {
                throw new BadRequestException("Header '" + name + "' is required");
            }
            return converter.convert(value);
        }

        @Override
        public EnumConverter enumConverter() {
            return converter instanceof EnumConverter ec ? ec : null;
        }
    }

    private record CookieResolver(String name, ValueConverter converter, String defaultValue, boolean required)
            implements ArgumentResolver, SingleValueResolver {
        @Override
        public Object resolve(byte[] body, RequestValueMap params, RequestValueMap queryParams,
                RequestValueMap headers) {
            return value(headers);
        }

        @Override
        public Object resolveDirect(ByteBuffer body, int bodyLen, RequestValueMap params,
                RequestValueMap queryParams, RequestValueMap headers) {
            return value(headers);
        }

        @Override
        public Object resolve(byte[] body, RequestValueMap params, RequestValueMap headers) {
            return value(headers);
        }

        @Override
        public Object resolveDirect(ByteBuffer body, int bodyLen, RequestValueMap params, RequestValueMap headers) {
            return value(headers);
        }

        private Object value(RequestValueMap headers) {
            String value = findCookieValue(headers.get("cookie"), name);
            if (value == null && defaultValue != null) {
                value = defaultValue;
            }
            if (value == null && required) {
                throw new BadRequestException("Cookie '" + name + "' is required");
            }
            return converter.convert(value);
        }

        @Override
        public Object value(String rawValue) {
            String value = findCookieValue(rawValue, name);
            if (value == null && defaultValue != null) {
                value = defaultValue;
            }
            if (value == null && required) {
                throw new BadRequestException("Cookie '" + name + "' is required");
            }
            return converter.convert(value);
        }
    }

    private record BodyResolver(
            Class<?> targetType,
            boolean required,
            int maxRetainedBytes,
            boolean allowBorrow,
            com.dslplatform.json.JsonReader.ReadObject<?> preboundReader)
            implements ArgumentResolver {
        @Override
        public Object resolve(byte[] body, RequestValueMap params, RequestValueMap queryParams,
                RequestValueMap headers) {
            return RequestBodyBinding.resolve(body, targetType, required, maxRetainedBytes, preboundReader);
        }

        @Override
        public Object resolveDirect(ByteBuffer body, int bodyLen, RequestValueMap params,
                RequestValueMap queryParams, RequestValueMap headers) {
            return RequestBodyBinding.resolveDirect(
                    body, bodyLen, targetType, required, maxRetainedBytes, allowBorrow, preboundReader);
        }

        @Override
        public Object resolve(byte[] body, RequestValueMap params, RequestValueMap headers) {
            return RequestBodyBinding.resolve(body, targetType, required, maxRetainedBytes, preboundReader);
        }

        @Override
        public Object resolveDirect(ByteBuffer body, int bodyLen, RequestValueMap params, RequestValueMap headers) {
            return RequestBodyBinding.resolveDirect(
                    body, bodyLen, targetType, required, maxRetainedBytes, allowBorrow, preboundReader);
        }

        Object resolveBinary(byte[] envelope, int bodyOff, int bodyLen, ByteBuffer inBuffer, byte[] bodyScratch) {
            return RequestBodyBinding.resolveBinarySlice(
                    envelope, bodyOff, bodyLen, inBuffer, bodyScratch, targetType, required,
                    maxRetainedBytes, allowBorrow, preboundReader);
        }
    }

    private record ValidatingBodyResolver(
            BodyResolver delegate,
            Class<?> targetType,
            com.reactor.rust.validation.GeneratedValidator preboundValidator) implements ArgumentResolver {
        Object resolveBinary(byte[] envelope, int bodyOff, int bodyLen, ByteBuffer inBuffer, byte[] bodyScratch) {
            return validate(delegate.resolveBinary(envelope, bodyOff, bodyLen, inBuffer, bodyScratch));
        }
        @Override
        public Object resolve(byte[] body, RequestValueMap params, RequestValueMap queryParams,
                RequestValueMap headers) {
            return validate(delegate.resolve(body, params, queryParams, headers));
        }

        @Override
        public Object resolveDirect(ByteBuffer body, int bodyLen, RequestValueMap params,
                RequestValueMap queryParams, RequestValueMap headers) {
            return validate(delegate.resolveDirect(body, bodyLen, params, queryParams, headers));
        }

        @Override
        public Object resolve(byte[] body, RequestValueMap params, RequestValueMap headers) {
            return validate(delegate.resolve(body, params, headers));
        }

        @Override
        public Object resolveDirect(
                ByteBuffer body,
                int bodyLen,
                RequestValueMap params,
                RequestValueMap headers) {
            return validate(delegate.resolveDirect(body, bodyLen, params, headers));
        }

        private Object validate(Object value) {
            if (value == null) {
                return null;
            }
            ValidationResult result = (preboundValidator != null && value.getClass() == targetType)
                    ? preboundValidator.validate(value)
                    : DTOValidator.getInstance().validate(value);
            if (result.hasErrors()) {
                throw new ValidationException(result);
            }
            return value;
        }
    }

    private enum NullResolver implements ArgumentResolver {
        INSTANCE;

        @Override
        public Object resolve(byte[] body, RequestValueMap params, RequestValueMap queryParams,
                RequestValueMap headers) {
            return null;
        }

        @Override
        public Object resolveDirect(ByteBuffer body, int bodyLen, RequestValueMap params,
                RequestValueMap queryParams, RequestValueMap headers) {
            return null;
        }

        @Override
        public Object resolve(byte[] body, RequestValueMap params, RequestValueMap headers) {
            return null;
        }

        @Override
        public Object resolveDirect(ByteBuffer body, int bodyLen, RequestValueMap params, RequestValueMap headers) {
            return null;
        }
    }

    private enum ZeroIntResolver implements ArgumentResolver {
        INSTANCE;

        @Override
        public Object resolve(byte[] body, RequestValueMap params, RequestValueMap queryParams,
                RequestValueMap headers) {
            return 0;
        }

        @Override
        public Object resolveDirect(ByteBuffer body, int bodyLen, RequestValueMap params,
                RequestValueMap queryParams, RequestValueMap headers) {
            return 0;
        }

        @Override
        public Object resolve(byte[] body, RequestValueMap params, RequestValueMap headers) {
            return 0;
        }

        @Override
        public Object resolveDirect(ByteBuffer body, int bodyLen, RequestValueMap params, RequestValueMap headers) {
            return 0;
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static ValueConverter converterFor(Class<?> targetType) {
        if (targetType == String.class) {
            return StringConverter.INSTANCE;
        }
        if (targetType == int.class || targetType == Integer.class) {
            return IntConverter.INSTANCE;
        }
        if (targetType == long.class || targetType == Long.class) {
            return LongConverter.INSTANCE;
        }
        if (targetType == short.class || targetType == Short.class) {
            return ShortConverter.INSTANCE;
        }
        if (targetType == double.class || targetType == Double.class) {
            return DoubleConverter.INSTANCE;
        }
        if (targetType == boolean.class || targetType == Boolean.class) {
            return BooleanConverter.INSTANCE;
        }
        if (targetType.isEnum()) {
            return new EnumConverter((Class<? extends Enum>) targetType);
        }

        return StringConverter.INSTANCE;
    }

    private enum StringConverter implements ValueConverter {
        INSTANCE;

        @Override
        public Object convert(String value) {
            return value;
        }
    }

    private enum IntConverter implements ValueConverter {
        INSTANCE;

        @Override
        public Object convert(String value) {
            if (value == null) return null;
            try {
                return Integer.parseInt(value);
            } catch (NumberFormatException e) {
                throw invalidNumber("integer", e);
            }
        }
    }

    private enum LongConverter implements ValueConverter {
        INSTANCE;

        @Override
        public Object convert(String value) {
            if (value == null) return null;
            try {
                return Long.parseLong(value);
            } catch (NumberFormatException e) {
                throw invalidNumber("long", e);
            }
        }
    }

    private enum ShortConverter implements ValueConverter {
        INSTANCE;

        @Override
        public Object convert(String value) {
            if (value == null) return null;
            try {
                return Short.parseShort(value);
            } catch (NumberFormatException e) {
                throw invalidNumber("short", e);
            }
        }
    }

    private enum DoubleConverter implements ValueConverter {
        INSTANCE;

        @Override
        public Object convert(String value) {
            if (value == null) return null;
            try {
                return Double.parseDouble(value);
            } catch (NumberFormatException e) {
                throw invalidNumber("double", e);
            }
        }
    }

    private enum BooleanConverter implements ValueConverter {
        INSTANCE;

        @Override
        public Object convert(String value) {
            if (value == null) {
                return null;
            }
            if ("true".equalsIgnoreCase(value)) {
                return true;
            }
            if ("false".equalsIgnoreCase(value)) {
                return false;
            }
            throw new BadRequestException("Invalid boolean parameter");
        }
    }

    private static final class EnumConverter implements ValueConverter {
        private final Class<? extends Enum> enumType;
        private final Enum<?>[] constants;
        private final String[] names;
        private final byte[][] asciiLowerNames;

        private EnumConverter(Class<? extends Enum> enumType) {
            this.enumType = enumType;
            this.constants = enumType.getEnumConstants();
            this.names = new String[constants.length];
            byte[][] lower = new byte[constants.length][];
            boolean allAscii = true;
            for (int i = 0; i < constants.length; i++) {
                String name = constants[i].name();
                names[i] = name;
                if (allAscii) {
                    byte[] bytes = new byte[name.length()];
                    for (int j = 0; j < name.length(); j++) {
                        char c = name.charAt(j);
                        if (c >= 128) {
                            allAscii = false;
                            break;
                        }
                        bytes[j] = (byte) ((c >= 'A' && c <= 'Z') ? (c | 0x20) : c);
                    }
                    lower[i] = bytes;
                }
            }
            this.asciiLowerNames = allAscii ? lower : null;
        }

        Enum<?> matchAsciiIgnoreCase(byte[] buf, int off, int len) {
            byte[][] lower = this.asciiLowerNames;
            if (lower == null) {
                return null;
            }
            for (int i = 0; i < len; i++) {
                if (buf[off + i] < 0) {
                    return null;
                }
            }
            for (int i = 0; i < lower.length; i++) {
                byte[] expected = lower[i];
                if (expected.length != len) {
                    continue;
                }
                boolean match = true;
                for (int j = 0; j < len; j++) {
                    int b = buf[off + j];
                    if (b >= 'A' && b <= 'Z') {
                        b |= 0x20;
                    }
                    if (b != expected[j]) {
                        match = false;
                        break;
                    }
                }
                if (match) {
                    return constants[i];
                }
            }
            throw new BadRequestException("Invalid " + enumType.getSimpleName() + " parameter");
        }

        @Override
        public Object convert(String value) {
            if (value == null) {
                return null;
            }
            for (int i = 0; i < names.length; i++) {
                if (names[i].equalsIgnoreCase(value)) {
                    return constants[i];
                }
            }
            throw new BadRequestException("Invalid " + enumType.getSimpleName() + " parameter");
        }
    }

    private static BadRequestException invalidNumber(String type, NumberFormatException e) {
        return new BadRequestException("Invalid " + type + " parameter", e);
    }

    private static String findCookieValue(String cookieHeader, String name) {
        if (cookieHeader == null || cookieHeader.isEmpty() || name == null || name.isEmpty()) {
            return null;
        }

        int start = 0;
        int len = cookieHeader.length();
        while (start < len) {
            while (start < len && (cookieHeader.charAt(start) == ' ' || cookieHeader.charAt(start) == '\t'
                    || cookieHeader.charAt(start) == ';')) {
                start++;
            }
            if (start >= len) {
                break;
            }
            int end = cookieHeader.indexOf(';', start);
            if (end < 0) {
                end = len;
            }
            int eqIdx = cookieHeader.indexOf('=', start);
            if (eqIdx > start && eqIdx < end) {
                int nameEnd = eqIdx;
                while (nameEnd > start && cookieHeader.charAt(nameEnd - 1) <= ' ') {
                    nameEnd--;
                }
                if (cookieNameMatches(cookieHeader, start, nameEnd, name)) {
                    int valStart = eqIdx + 1;
                    int valEnd = end;
                    while (valStart < valEnd && cookieHeader.charAt(valStart) <= ' ') {
                        valStart++;
                    }
                    while (valEnd > valStart && cookieHeader.charAt(valEnd - 1) <= ' ') {
                        valEnd--;
                    }
                    return UrlCodec.decodeComponent(cookieHeader.substring(valStart, valEnd), false);
                }
            }
            start = end + 1;
        }
        return null;
    }

    private static boolean cookieNameMatches(String header, int start, int end, String target) {
        int nameLen = end - start;
        boolean hasPercent = false;
        for (int i = start; i < end; i++) {
            if (header.charAt(i) == '%') {
                hasPercent = true;
                break;
            }
        }
        if (!hasPercent) {
            return nameLen == target.length() && header.regionMatches(start, target, 0, nameLen);
        }
        return target.equals(UrlCodec.decodeComponent(header.substring(start, end), false));
    }
}
