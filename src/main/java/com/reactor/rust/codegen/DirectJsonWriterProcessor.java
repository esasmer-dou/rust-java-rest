package com.reactor.rust.codegen;

import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.ProcessingEnvironment;
import javax.annotation.processing.RoundEnvironment;
import javax.annotation.processing.SupportedSourceVersion;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.RecordComponentElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.tools.Diagnostic;
import javax.tools.FileObject;
import javax.tools.JavaFileObject;
import javax.tools.StandardLocation;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Generates exact-class record writers for the direct ByteBuffer JSON path. */
@SupportedSourceVersion(SourceVersion.RELEASE_21)
public final class DirectJsonWriterProcessor extends AbstractProcessor {

    private static final String ANNOTATION =
            "com.reactor.rust.annotations.GenerateDirectJsonWriter";
    private static final String COMPILED_JSON =
            "com.dslplatform.json.CompiledJson";
    private static final String JSON_ATTRIBUTE =
            "com.dslplatform.json.JsonAttribute";
    private static final String PROVIDER_PREFIX = "ReactorDirectJsonWriterProvider_";
    private static final String SERVICE =
            "META-INF/services/com.reactor.rust.json.DirectJsonWriterProvider";
    private static final String SWAR_OPTION = "reactor.json.swar";

    private final List<WriterModel> writers = new ArrayList<>();
    private final Set<String> generated = new HashSet<>();
    private final Map<String, String> generatedWriterTypes = new LinkedHashMap<>();
    private boolean providerGenerated;
    private boolean swarEnabled;

    @Override
    public synchronized void init(ProcessingEnvironment environment) {
        super.init(environment);
        if (environment.getOptions().containsKey(SWAR_OPTION)) {
            String option = environment.getOptions().get(SWAR_OPTION);
            if (!"true".equals(option) && !"false".equals(option)) {
                environment.getMessager().printMessage(Diagnostic.Kind.ERROR,
                        "-A" + SWAR_OPTION + " must be true or false");
            }
            swarEnabled = "true".equals(option);
        }
    }

    @Override
    public Set<String> getSupportedOptions() {
        return Set.of(SWAR_OPTION);
    }

    @Override
    public Set<String> getSupportedAnnotationTypes() {
        return Set.of(ANNOTATION, COMPILED_JSON);
    }

    @Override
    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment roundEnv) {
        List<CandidateRecord> candidates = new ArrayList<>();
        Set<String> seenInRound = new HashSet<>();
        TypeElement marker = processingEnv.getElementUtils().getTypeElement(ANNOTATION);
        if (marker != null) {
            for (Element element : roundEnv.getElementsAnnotatedWith(marker)) {
                if (!(element instanceof TypeElement record) || record.getKind() != ElementKind.RECORD) {
                    error(element, "@GenerateDirectJsonWriter requires a record");
                    continue;
                }
                if (seenInRound.add(record.getQualifiedName().toString())) {
                    candidates.add(new CandidateRecord(record, true));
                }
            }
        }
        TypeElement compiledJson = processingEnv.getElementUtils().getTypeElement(COMPILED_JSON);
        if (compiledJson != null) {
            for (Element element : roundEnv.getElementsAnnotatedWith(compiledJson)) {
                if (element instanceof TypeElement record && isAutoEligibleCompiledJsonRecord(record)) {
                    if (seenInRound.add(record.getQualifiedName().toString())) {
                        candidates.add(new CandidateRecord(record, false));
                    }
                }
            }
        }
        List<PreparedWriter> prepared = new ArrayList<>(candidates.size());
        for (CandidateRecord candidate : candidates) {
            PreparedWriter ready = prepareWriter(candidate.record(), candidate.explicit());
            if (ready != null) {
                prepared.add(ready);
                if (isAccessibleFromPackage(candidate.record())) {
                    generatedWriterTypes.put(
                            candidate.record().getQualifiedName().toString(),
                            ready.generatedName());
                }
            }
        }
        for (PreparedWriter ready : prepared) {
            emitWriter(ready);
        }
        if (roundEnv.processingOver() && !providerGenerated && !writers.isEmpty()) {
            providerGenerated = true;
            generateProvider();
        }
        // Return false so DSL-JSON's own CompiledJson processor still runs for @RequestBody/parse readers.
        return false;
    }

    private boolean isAutoEligibleCompiledJsonRecord(TypeElement record) {
        if (record.getKind() != ElementKind.RECORD
                || !record.getTypeParameters().isEmpty()
                || !isAccessibleFromPackage(record)
                || hasExplicitDirectWriterAnnotation(record)) {
            return false;
        }
        if (!hasDefaultCompiledJsonAnnotation(record)) {
            return false;
        }
        for (RecordComponentElement component : record.getRecordComponents()) {
            if (hasJsonAttribute(record, component)) {
                return false;
            }
        }
        for (Element enclosed : record.getEnclosedElements()) {
            if (hasAnnotation(enclosed, JSON_ATTRIBUTE)) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasJsonAttribute(TypeElement record, RecordComponentElement component) {
        if (hasAnnotation(component, JSON_ATTRIBUTE)
                || (component.getAccessor() != null && hasAnnotation(component.getAccessor(), JSON_ATTRIBUTE))) {
            return true;
        }
        for (Element enclosed : record.getEnclosedElements()) {
            if (enclosed.getSimpleName().equals(component.getSimpleName())
                    && hasAnnotation(enclosed, JSON_ATTRIBUTE)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isAccessibleFromPackage(TypeElement type) {
        Element current = type;
        while (current instanceof TypeElement enclosing) {
            if (!enclosing.getModifiers().contains(Modifier.PUBLIC)) {
                return false;
            }
            if (enclosing.getEnclosingElement() instanceof TypeElement
                    && !enclosing.getModifiers().contains(Modifier.STATIC)) {
                return false;
            }
            current = enclosing.getEnclosingElement();
        }
        return true;
    }

    private static boolean hasExplicitDirectWriterAnnotation(TypeElement type) {
        return hasAnnotation(type, ANNOTATION);
    }

    private static boolean hasDefaultCompiledJsonAnnotation(TypeElement type) {
        for (AnnotationMirror mirror : type.getAnnotationMirrors()) {
            Element anno = mirror.getAnnotationType().asElement();
            if (anno instanceof TypeElement te && te.getQualifiedName().contentEquals(COMPILED_JSON)) {
                return mirror.getElementValues().isEmpty();
            }
        }
        return false;
    }

    private static boolean hasAnnotation(Element element, String qualifiedName) {
        for (AnnotationMirror mirror : element.getAnnotationMirrors()) {
            Element anno = mirror.getAnnotationType().asElement();
            if (anno instanceof TypeElement te && te.getQualifiedName().contentEquals(qualifiedName)) {
                return true;
            }
        }
        return false;
    }

    private static String writerSimpleName(TypeElement record) {
        if (!(record.getEnclosingElement() instanceof TypeElement)) {
            return record.getSimpleName() + "DirectJsonWriter";
        }
        List<String> parts = new ArrayList<>();
        Element current = record;
        while (current instanceof TypeElement te) {
            parts.add(te.getSimpleName().toString());
            current = te.getEnclosingElement();
        }
        StringBuilder name = new StringBuilder();
        for (int i = parts.size() - 1; i >= 0; i--) {
            if (name.length() > 0) name.append('_');
            name.append(parts.get(i));
        }
        return name.append("DirectJsonWriter").toString();
    }

    private PreparedWriter prepareWriter(TypeElement record, boolean explicit) {
        String packageName = processingEnv.getElementUtils().getPackageOf(record)
                .getQualifiedName().toString();
        String simpleName = writerSimpleName(record);
        String generatedName = packageName.isEmpty() ? simpleName : packageName + "." + simpleName;
        if (!generated.add(generatedName)) {
            return null;
        }

        LinkedHashSet<String> visiting = new LinkedHashSet<>();
        visiting.add(record.getQualifiedName().toString());
        List<ComponentModel> components = components(record, visiting, explicit);
        if (components == null) {
            if (explicit) {
                error(record, "Direct JSON generation found an unsupported or recursive component. "
                        + "Supported values are scalars, nested records, Optional, arrays and Iterable values. "
                        + "Use an explicit business writer for maps, byte arrays or cyclic graphs.");
            }
            return null;
        }
        return new PreparedWriter(record, packageName, simpleName, generatedName, components);
    }

    private void emitWriter(PreparedWriter ready) {
        TypeElement record = ready.record();
        String packageName = ready.packageName();
        String simpleName = ready.simpleName();
        String generatedName = ready.generatedName();
        List<ComponentModel> components = ready.components();
        String rootRecordName = record.getQualifiedName().toString();

        try {
            FieldTable fieldTable = fieldTable(components, swarEnabled, rootRecordName);
            JavaFileObject source = processingEnv.getFiler().createSourceFile(generatedName, record);
            try (Writer writer = source.openWriter()) {
                if (!packageName.isEmpty()) {
                    writer.write("package " + packageName + ";\n\n");
                }
                writer.write("public final class " + simpleName
                        + " implements com.reactor.rust.json.DirectJsonWriter<"
                        + record.getQualifiedName() + "> {\n");
                if (!swarEnabled || fieldTable.bytes().length > 0) {
                    writeFieldTable(writer, fieldTable.bytes());
                }
                writer.write("    public static final " + simpleName + " INSTANCE = new "
                        + simpleName + "();\n\n");
                writer.write("    @Override\n");
                writer.write("    public int write(" + record.getQualifiedName()
                        + " value, java.nio.ByteBuffer out, int offset) {\n");
                writer.write("        return writeInto(value, com.reactor.rust.json.JsonBufferWriter.reusableStaged(out, offset));\n");
                writer.write("    }\n\n");
                writer.write("    @Override\n");
                writer.write("    public int writeFramed(" + record.getQualifiedName()
                        + " value, com.reactor.rust.json.JsonBufferWriter json, java.nio.ByteBuffer out, int offset) {\n");
                writer.write("        writeElement(value, json);\n");
                writer.write("        return json.result();\n");
                writer.write("    }\n\n");
                writer.write("    @Override\n");
                writer.write("    public boolean supportsElementWrite() {\n");
                writer.write("        return true;\n");
                writer.write("    }\n\n");
                writer.write("    @Override\n");
                writer.write("    public void writeElement(" + record.getQualifiedName()
                        + " value, com.reactor.rust.json.JsonBufferWriter json) {\n");
                writer.write("        if (value == null) {\n");
                writer.write("            json.nullValue();\n");
                writer.write("            return;\n");
                writer.write("        }\n");
                if (swarEnabled || components.isEmpty()) {
                    writer.write("        json.beginObject();\n");
                }
                int[] sequence = {0};
                writeComponents(writer, components, "value", "        ", sequence, fieldTable, rootRecordName);
                writer.write("        json.endObject();\n");
                writer.write("    }\n\n");
                writer.write("    private static int writeInto(" + record.getQualifiedName()
                        + " value, com.reactor.rust.json.JsonBufferWriter json) {\n");
                writer.write("        INSTANCE.writeElement(value, json);\n");
                writer.write("        return json.result();\n");
                writer.write("    }\n");
                writer.write("}\n");
            }
            String binaryName = processingEnv.getElementUtils().getBinaryName(record).toString();
            writers.add(new WriterModel(record.getQualifiedName().toString(), binaryName, generatedName));
        } catch (IOException failure) {
            error(record, "Failed to generate direct JSON writer: " + failure.getMessage());
        }
    }

    private List<ComponentModel> components(TypeElement record, LinkedHashSet<String> visiting, boolean explicit) {
        List<ComponentModel> components = new ArrayList<>();
        for (RecordComponentElement component : record.getRecordComponents()) {
            if (!explicit && hasJsonAttribute(record, component)) {
                return null;
            }
            ValueModel value = valueModel(component.asType(), visiting, explicit);
            if (value == null) {
                return null;
            }
            components.add(new ComponentModel(component.getSimpleName().toString(), value));
        }
        return components;
    }

    private ValueModel valueModel(TypeMirror type, LinkedHashSet<String> visiting, boolean explicit) {
        TypeKind kind = type.getKind();
        if (kind == TypeKind.BYTE || kind == TypeKind.SHORT || kind == TypeKind.INT) {
            return ValueModel.scalar(ValueKind.INT);
        }
        if (kind == TypeKind.LONG) {
            return ValueModel.scalar(ValueKind.LONG);
        }
        if (kind == TypeKind.DOUBLE || (explicit && kind == TypeKind.FLOAT)) {
            return ValueModel.scalar(ValueKind.DOUBLE);
        }
        if (kind == TypeKind.BOOLEAN) {
            return ValueModel.scalar(ValueKind.BOOLEAN);
        }
        if (explicit && kind == TypeKind.CHAR) {
            return ValueModel.scalar(ValueKind.CHARACTER);
        }
        if (kind == TypeKind.ARRAY) {
            TypeMirror component = ((ArrayType) type).getComponentType();
            if (component.getKind() == TypeKind.BYTE || component.getKind() == TypeKind.CHAR) {
                return null;
            }
            ValueModel element = valueModel(component, visiting, explicit);
            return element == null ? null : ValueModel.container(ValueKind.ARRAY, element);
        }

        String name = processingEnv.getTypeUtils().erasure(type).toString();
        if (name.equals("java.lang.String")) {
            return ValueModel.scalar(ValueKind.STRING);
        }
        if (name.equals("java.lang.Byte") || name.equals("java.lang.Short")
                || name.equals("java.lang.Integer")) {
            return ValueModel.scalar(ValueKind.BOXED_INT);
        }
        if (name.equals("java.lang.Long")) {
            return ValueModel.scalar(ValueKind.BOXED_LONG);
        }
        if (name.equals("java.lang.Double") || (explicit && name.equals("java.lang.Float"))) {
            return ValueModel.scalar(ValueKind.BOXED_DOUBLE);
        }
        if (name.equals("java.lang.Boolean")) {
            return ValueModel.scalar(ValueKind.BOXED_BOOLEAN);
        }
        if (explicit && name.equals("java.lang.Character")) {
            return ValueModel.scalar(ValueKind.TO_STRING);
        }
        if (name.equals("java.math.BigDecimal") || name.equals("java.math.BigInteger")) {
            return ValueModel.scalar(ValueKind.DECIMAL);
        }
        if (name.equals("java.util.UUID")) {
            return ValueModel.scalar(ValueKind.UUID);
        }
        if (explicit && name.equals("java.time.LocalDate")) {
            return ValueModel.scalar(ValueKind.LOCAL_DATE);
        }
        if (explicit && name.startsWith("java.time.")) {
            return ValueModel.scalar(ValueKind.TO_STRING);
        }

        Element element = processingEnv.getTypeUtils().asElement(type);
        if (element != null && element.getKind() == ElementKind.ENUM) {
            if (element instanceof TypeElement enumType && !enumOverridesToString(enumType)) {
                return ValueModel.scalar(ValueKind.ENUM_NAME);
            }
            return ValueModel.scalar(ValueKind.TO_STRING);
        }
        if (name.equals("java.util.Optional")) {
            ValueModel elementValue = genericValue(type, visiting, explicit);
            return elementValue == null ? null : ValueModel.container(ValueKind.OPTIONAL, elementValue);
        }
        if (name.equals("java.util.List") || name.equals("java.util.ArrayList")) {
            ValueModel elementValue = genericValue(type, visiting, explicit);
            return elementValue == null ? null : ValueModel.container(ValueKind.LIST, elementValue);
        }
        if (isIterable(type)) {
            ValueModel elementValue = genericValue(type, visiting, explicit);
            return elementValue == null ? null : ValueModel.container(ValueKind.ITERABLE, elementValue);
        }
        if (element instanceof TypeElement nestedRecord && nestedRecord.getKind() == ElementKind.RECORD) {
            if (!explicit && (!isAccessibleFromPackage(nestedRecord)
                    || (hasAnnotation(nestedRecord, COMPILED_JSON) && !hasDefaultCompiledJsonAnnotation(nestedRecord)))) {
                return null;
            }
            String recordName = nestedRecord.getQualifiedName().toString();
            if (!visiting.add(recordName)) {
                return null;
            }
            List<ComponentModel> nestedComponents = components(nestedRecord, visiting, explicit);
            visiting.remove(recordName);
            return nestedComponents == null ? null : ValueModel.record(recordName, nestedComponents);
        }
        return null;
    }

    private ValueModel genericValue(TypeMirror type, LinkedHashSet<String> visiting, boolean explicit) {
        if (!(type instanceof DeclaredType declared) || declared.getTypeArguments().size() != 1) {
            return null;
        }
        TypeMirror argument = declared.getTypeArguments().get(0);
        if (argument.getKind() == TypeKind.WILDCARD || argument.getKind() == TypeKind.TYPEVAR) {
            return null;
        }
        return valueModel(argument, visiting, explicit);
    }

    private boolean isIterable(TypeMirror type) {
        TypeElement iterable = processingEnv.getElementUtils().getTypeElement("java.lang.Iterable");
        return iterable != null && processingEnv.getTypeUtils().isAssignable(
                processingEnv.getTypeUtils().erasure(type),
                processingEnv.getTypeUtils().erasure(iterable.asType()));
    }

    private static boolean enumOverridesToString(TypeElement enumType) {
        for (Element enclosed : enumType.getEnclosedElements()) {
            if (enclosed.getKind() == ElementKind.METHOD
                    && enclosed.getSimpleName().contentEquals("toString")
                    && ((javax.lang.model.element.ExecutableElement) enclosed).getParameters().isEmpty()) {
                return true;
            }
            if (enclosed.getKind() == ElementKind.ENUM_CONSTANT) {
                for (Element member : enclosed.getEnclosedElements()) {
                    if (member.getKind() == ElementKind.METHOD
                            && member.getSimpleName().contentEquals("toString")
                            && ((javax.lang.model.element.ExecutableElement) member).getParameters().isEmpty()) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private void writeComponents(
            Writer writer,
            List<ComponentModel> components,
            String owner,
            String indent,
            int[] sequence,
            FieldTable fieldTable,
            String rootRecordName) throws IOException {
        for (int index = 0; index < components.size(); index++) {
            ComponentModel component = components.get(index);
            if (swarEnabled && index > 0) {
                writer.write(indent + "json.comma();\n");
            }
            String accessor = owner + "." + component.name() + "()";
            String fieldKey = swarEnabled
                    ? component.name()
                    : (index == 0 ? "{" : ",") + component.name();
            FieldSlice field = fieldTable.fields().get(fieldKey);
            writeFieldPrefix(writer, field, indent);
            writeValue(writer, component.value(), accessor, indent, sequence, fieldTable, rootRecordName);
        }
    }

    private static void writeFieldPrefix(Writer writer, FieldSlice field, String indent) throws IOException {
        if (field.literalLength() != 0) {
            writer.write(indent + "json.writePrebakedLiteral(0x"
                    + Long.toHexString(field.words()[0]) + "L, 0x"
                    + Long.toHexString(field.words()[1]) + "L, " + field.literalLength() + ");\n");
            return;
        }
        for (long word : field.words()) {
            writer.write(indent + "json.writePrebakedLong(0x"
                    + Long.toHexString(word) + "L);\n");
        }
        if (field.length() > 0) {
            writer.write(indent + "json.fieldPrefix(FIELD_PREFIXES, "
                    + field.offset() + ", " + field.length() + ");\n");
        }
    }

    private void writeValue(
            Writer writer,
            ValueModel model,
            String expression,
            String indent,
            int[] sequence,
            FieldTable fieldTable,
            String rootRecordName) throws IOException {
        switch (model.kind()) {
            case INT -> writer.write(indent + "json.number(" + expression + ");\n");
            case LONG -> writer.write(indent + "json.number(" + expression + ");\n");
            case DOUBLE -> writer.write(indent + "json.number(" + expression + ");\n");
            case BOOLEAN -> writer.write(indent + "json.bool(" + expression + ");\n");
            case CHARACTER -> writer.write(indent + "json.string(String.valueOf(" + expression + "));\n");
            case STRING -> writer.write(indent + "json.string(" + expression + ");\n");
            case UUID -> writer.write(indent + "json.uuid(" + expression + ");\n");
            case LOCAL_DATE -> writer.write(indent + "json.localDate(" + expression + ");\n");
            case ENUM_NAME -> writer.write(indent + "json.enumName(" + expression + ");\n");
            case TO_STRING -> writeNullableToString(writer, expression, indent, false, sequence);
            case DECIMAL -> writeNullableToString(writer, expression, indent, true, sequence);
            case BOXED_INT -> writeNullableNumber(writer, expression, indent, "intValue", sequence);
            case BOXED_LONG -> writeNullableNumber(writer, expression, indent, "longValue", sequence);
            case BOXED_DOUBLE -> writeNullableNumber(writer, expression, indent, "doubleValue", sequence);
            case BOXED_BOOLEAN -> writeNullableBoolean(writer, expression, indent, sequence);
            case RECORD -> writeRecord(writer, model, expression, indent, sequence, fieldTable, rootRecordName);
            case ARRAY, LIST, ITERABLE -> writeArrayLike(writer, model, expression, indent, sequence, fieldTable, rootRecordName);
            case OPTIONAL -> writeOptional(writer, model, expression, indent, sequence, fieldTable, rootRecordName);
        }
    }

    private String delegateWriterFor(ValueModel model, String rootRecordName) {
        String recordType = model.recordType();
        if (recordType == null || recordType.equals(rootRecordName)) {
            return null;
        }
        return generatedWriterTypes.get(recordType);
    }

    private void writeRecord(
            Writer writer,
            ValueModel model,
            String expression,
            String indent,
            int[] sequence,
            FieldTable fieldTable,
            String rootRecordName) throws IOException {
        String delegate = delegateWriterFor(model, rootRecordName);
        if (delegate != null) {
            writer.write(indent + delegate + ".INSTANCE.writeElement(" + expression + ", json);\n");
            return;
        }
        String local = "nested_" + sequence[0]++;
        writer.write(indent + "var " + local + " = " + expression + ";\n");
        writer.write(indent + "if (" + local + " == null) {\n");
        writer.write(indent + "    json.nullValue();\n");
        writer.write(indent + "} else {\n");
        if (swarEnabled || model.components().isEmpty()) {
            writer.write(indent + "    json.beginObject();\n");
        }
        writeComponents(writer, model.components(), local, indent + "    ", sequence, fieldTable, rootRecordName);
        writer.write(indent + "    json.endObject();\n");
        writer.write(indent + "}\n");
    }

    private void writeArrayLike(
            Writer writer,
            ValueModel model,
            String expression,
            String indent,
            int[] sequence,
            FieldTable fieldTable,
            String rootRecordName) throws IOException {
        String local = "values_" + sequence[0]++;
        writer.write(indent + "var " + local + " = " + expression + ";\n");
        writer.write(indent + "if (" + local + " == null) {\n");
        writer.write(indent + "    json.nullValue();\n");
        writer.write(indent + "} else {\n");
        writer.write(indent + "    json.beginArray();\n");
        if (model.kind() == ValueKind.ARRAY) {
            String idx = "idx_" + sequence[0]++;
            writer.write(indent + "    for (int " + idx + " = 0; " + idx + " < " + local + ".length; " + idx + "++) {\n");
            writer.write(indent + "        if (" + idx + " > 0) json.comma();\n");
            writeValue(writer, model.element(), local + "[" + idx + "]", indent + "        ", sequence, fieldTable, rootRecordName);
            writer.write(indent + "    }\n");
        } else if (model.kind() == ValueKind.LIST) {
            String idx = "idx_" + sequence[0]++;
            String len = "len_" + sequence[0]++;
            String first = "first_" + sequence[0]++;
            String item = "item_" + sequence[0]++;
            writer.write(indent + "    if (" + local + " instanceof java.util.RandomAccess) {\n");
            writer.write(indent + "        for (int " + idx + " = 0, " + len + " = " + local + ".size(); " + idx + " < " + len + "; " + idx + "++) {\n");
            writer.write(indent + "            if (" + idx + " > 0) json.comma();\n");
            writeValue(writer, model.element(), local + ".get(" + idx + ")", indent + "            ", sequence, fieldTable, rootRecordName);
            writer.write(indent + "        }\n");
            writer.write(indent + "    } else {\n");
            writer.write(indent + "        boolean " + first + " = true;\n");
            writer.write(indent + "        for (var " + item + " : " + local + ") {\n");
            writer.write(indent + "            if (!" + first + ") json.comma();\n");
            writer.write(indent + "            " + first + " = false;\n");
            writeValue(writer, model.element(), item, indent + "            ", sequence, fieldTable, rootRecordName);
            writer.write(indent + "        }\n");
            writer.write(indent + "    }\n");
        } else {
            String first = "first_" + sequence[0]++;
            String item = "item_" + sequence[0]++;
            writer.write(indent + "    boolean " + first + " = true;\n");
            writer.write(indent + "    for (var " + item + " : " + local + ") {\n");
            writer.write(indent + "        if (!" + first + ") json.comma();\n");
            writer.write(indent + "        " + first + " = false;\n");
            writeValue(writer, model.element(), item, indent + "        ", sequence, fieldTable, rootRecordName);
            writer.write(indent + "    }\n");
        }
        writer.write(indent + "    json.endArray();\n");
        writer.write(indent + "}\n");
    }

    private void writeOptional(
            Writer writer,
            ValueModel model,
            String expression,
            String indent,
            int[] sequence,
            FieldTable fieldTable,
            String rootRecordName) throws IOException {
        String local = "optional_" + sequence[0]++;
        writer.write(indent + "var " + local + " = " + expression + ";\n");
        writer.write(indent + "if (" + local + " == null || " + local + ".isEmpty()) {\n");
        writer.write(indent + "    json.nullValue();\n");
        writer.write(indent + "} else {\n");
        writeValue(writer, model.element(), local + ".get()", indent + "    ", sequence, fieldTable, rootRecordName);
        writer.write(indent + "}\n");
    }

    private void writeNullableToString(
            Writer writer,
            String expression,
            String indent,
            boolean rawNumber,
            int[] sequence) throws IOException {
        String local = "scalar_" + sequence[0]++;
        writer.write(indent + "var " + local + " = " + expression + ";\n");
        writer.write(indent + "if (" + local + " == null) json.nullValue(); else json."
                + (rawNumber ? "rawAscii" : "string") + "(" + local + ".toString());\n");
    }

    private void writeNullableNumber(
            Writer writer, String expression, String indent, String method, int[] sequence) throws IOException {
        String local = "number_" + sequence[0]++;
        writer.write(indent + "var " + local + " = " + expression + ";\n");
        writer.write(indent + "if (" + local + " == null) json.nullValue(); else json.number("
                + local + "." + method + "());\n");
    }

    private void writeNullableBoolean(
            Writer writer, String expression, String indent, int[] sequence) throws IOException {
        String local = "boolean_" + sequence[0]++;
        writer.write(indent + "var " + local + " = " + expression + ";\n");
        writer.write(indent + "if (" + local + " == null) json.nullValue(); else json.bool("
                + local + ".booleanValue());\n");
    }

    private FieldTable fieldTable(List<ComponentModel> components, boolean swarEnabled, String rootRecordName) {
        LinkedHashSet<String> keys = new LinkedHashSet<>();
        collectFieldNames(components, keys, swarEnabled, rootRecordName);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        Map<String, FieldSlice> fields = new LinkedHashMap<>();
        for (String key : keys) {
            byte[] encoded;
            if (swarEnabled) {
                encoded = ("\"" + key + "\":").getBytes(StandardCharsets.UTF_8);
            } else {
                char lead = key.charAt(0);
                encoded = (lead + "\"" + key.substring(1) + "\":").getBytes(StandardCharsets.UTF_8);
            }
            if (swarEnabled && encoded.length >= Long.BYTES && encoded.length <= 2 * Long.BYTES) {
                fields.put(key, new FieldSlice(bytes.size(), 0,
                        new long[]{prebakedWord(encoded, 0), prebakedWord(encoded, encoded.length - Long.BYTES)},
                        encoded.length));
                continue;
            }
            long[] words = new long[swarEnabled ? encoded.length / Long.BYTES : 0];
            int offset = 0;
            for (int word = 0; word < words.length; word++) {
                for (int lane = 0; lane < Long.BYTES; lane++) {
                    words[word] |= (encoded[offset++] & 255L) << (lane * Byte.SIZE);
                }
            }
            int tail = encoded.length - offset;
            fields.put(key, new FieldSlice(bytes.size(), tail, words, 0));
            bytes.write(encoded, offset, tail);
        }
        return new FieldTable(bytes.toByteArray(), Map.copyOf(fields));
    }

    private static long prebakedWord(byte[] encoded, int offset) {
        long word = 0;
        for (int lane = 0; lane < Long.BYTES; lane++) {
            word |= (encoded[offset + lane] & 255L) << (lane * Byte.SIZE);
        }
        return word;
    }

    private void collectFieldNames(
            List<ComponentModel> components, Set<String> names, boolean swarEnabled, String rootRecordName) {
        for (int index = 0; index < components.size(); index++) {
            ComponentModel component = components.get(index);
            names.add(swarEnabled ? component.name() : (index == 0 ? "{" : ",") + component.name());
            collectNestedFieldNames(component.value(), names, swarEnabled, rootRecordName);
        }
    }

    private void collectNestedFieldNames(
            ValueModel value, Set<String> names, boolean swarEnabled, String rootRecordName) {
        if (value.kind() == ValueKind.RECORD && delegateWriterFor(value, rootRecordName) == null) {
            collectFieldNames(value.components(), names, swarEnabled, rootRecordName);
        }
        if (value.element() != null) {
            collectNestedFieldNames(value.element(), names, swarEnabled, rootRecordName);
        }
    }

    private static void writeFieldTable(Writer writer, byte[] bytes) throws IOException {
        writer.write("    private static final byte[] FIELD_PREFIXES = {");
        for (int index = 0; index < bytes.length; index++) {
            if (index > 0) {
                writer.write(", ");
            }
            writer.write(Byte.toString(bytes[index]));
        }
        writer.write("};\n");
    }

    private void generateProvider() {
        writers.sort(Comparator.comparing(WriterModel::recordType));
        String simpleName = PROVIDER_PREFIX + stableSuffix(writers);
        String provider = "com.reactor.generated." + simpleName;
        try {
            JavaFileObject source = processingEnv.getFiler().createSourceFile(provider);
            try (Writer writer = source.openWriter()) {
                writer.write("package com.reactor.generated;\n\n");
                writer.write("public final class " + simpleName
                        + " implements com.reactor.rust.json.DirectJsonWriterProvider {\n");
                writer.write("    @Override\n");
                writer.write("    public com.reactor.rust.json.DirectJsonWriter<?> findWriter(Class<?> type) {\n");
                if (writers.size() <= 8) {
                    for (WriterModel model : writers) {
                        writer.write("        if (type == " + model.recordType() + ".class) return "
                                + model.writerType() + ".INSTANCE;\n");
                    }
                    writer.write("        return null;\n");
                } else {
                    writer.write("        return switch (type.getName()) {\n");
                    for (WriterModel model : writers) {
                        writer.write("            case \"" + model.binaryName() + "\" -> type == "
                                + model.recordType() + ".class ? " + model.writerType() + ".INSTANCE : null;\n");
                    }
                    writer.write("            default -> null;\n");
                    writer.write("        };\n");
                }
                writer.write("    }\n");
                writer.write("}\n");
            }
            FileObject service = processingEnv.getFiler().createResource(
                    StandardLocation.CLASS_OUTPUT, "", SERVICE);
            try (Writer writer = service.openWriter()) {
                writer.write(provider);
                writer.write('\n');
            }
        } catch (IOException failure) {
            processingEnv.getMessager().printMessage(
                    Diagnostic.Kind.ERROR,
                    "Failed to generate direct JSON writer provider: " + failure.getMessage());
        }
    }

    private static String stableSuffix(List<WriterModel> models) {
        long hash = 0xcbf29ce484222325L;
        for (WriterModel model : models) {
            String value = model.recordType();
            for (int index = 0; index < value.length(); index++) {
                hash ^= value.charAt(index);
                hash *= 0x100000001b3L;
            }
            hash ^= '\n';
            hash *= 0x100000001b3L;
        }
        return Long.toUnsignedString(hash, 16);
    }

    private void error(Element element, String message) {
        processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR, message, element);
    }

    private enum ValueKind {
        INT,
        LONG,
        DOUBLE,
        BOOLEAN,
        BOXED_INT,
        BOXED_LONG,
        BOXED_DOUBLE,
        BOXED_BOOLEAN,
        STRING,
        UUID,
        LOCAL_DATE,
        ENUM_NAME,
        TO_STRING,
        DECIMAL,
        CHARACTER,
        RECORD,
        ARRAY,
        LIST,
        ITERABLE,
        OPTIONAL
    }

    private record ValueModel(
            ValueKind kind,
            ValueModel element,
            String recordType,
            List<ComponentModel> components) {

        static ValueModel scalar(ValueKind kind) {
            return new ValueModel(kind, null, null, List.of());
        }

        static ValueModel container(ValueKind kind, ValueModel element) {
            return new ValueModel(kind, element, null, List.of());
        }

        static ValueModel record(String recordType, List<ComponentModel> components) {
            return new ValueModel(ValueKind.RECORD, null, recordType, List.copyOf(components));
        }
    }

    private record CandidateRecord(TypeElement record, boolean explicit) {}

    private record PreparedWriter(
            TypeElement record,
            String packageName,
            String simpleName,
            String generatedName,
            List<ComponentModel> components) {}

    private record ComponentModel(String name, ValueModel value) {}

    private record FieldSlice(int offset, int length, long[] words, int literalLength) {}

    private record FieldTable(byte[] bytes, Map<String, FieldSlice> fields) {}

    private record WriterModel(String recordType, String binaryName, String writerType) {}
}
