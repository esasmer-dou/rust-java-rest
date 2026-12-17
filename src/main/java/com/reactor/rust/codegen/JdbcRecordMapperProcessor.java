package com.reactor.rust.codegen;

import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.RoundEnvironment;
import javax.annotation.processing.SupportedSourceVersion;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.RecordComponentElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.tools.Diagnostic;
import javax.tools.JavaFileObject;
import java.io.IOException;
import java.io.Writer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Generates direct JDBC row mappers for record DTOs. */
@SupportedSourceVersion(SourceVersion.RELEASE_21)
public final class JdbcRecordMapperProcessor extends AbstractProcessor {

    private static final String ANNOTATION = "com.reactor.rust.annotations.GenerateJdbcMapper";
    private static final String COLUMN = "com.reactor.rust.annotations.JdbcColumn";
    private final Set<String> generated = new HashSet<>();

    @Override
    public Set<String> getSupportedAnnotationTypes() {
        return Set.of(ANNOTATION);
    }

    @Override
    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment roundEnv) {
        TypeElement marker = processingEnv.getElementUtils().getTypeElement(ANNOTATION);
        if (marker == null) {
            return false;
        }
        for (Element element : roundEnv.getElementsAnnotatedWith(marker)) {
            if (!(element instanceof TypeElement record) || record.getKind() != ElementKind.RECORD) {
                error(element, "@GenerateJdbcMapper requires a record");
                continue;
            }
            generate(record);
        }
        return true;
    }

    private void generate(TypeElement record) {
        String packageName = processingEnv.getElementUtils().getPackageOf(record)
                .getQualifiedName().toString();
        String simpleName = record.getSimpleName() + "JdbcMapper";
        String generatedName = packageName + "." + simpleName;
        if (!generated.add(generatedName)) {
            return;
        }

        List<ComponentModel> components = new ArrayList<>();
        int ordinalIndex = 0;
        boolean needsInstant = false;
        boolean needsEnum = false;
        for (RecordComponentElement component : record.getRecordComponents()) {
            String column = columnName(component);
            String quoted = "\"" + escape(column) + "\"";
            TypeMirror type = component.asType();
            String expression = readExpression(type, quoted);
            if (expression == null) {
                error(component, "Unsupported generated JDBC component type: " + type);
                return;
            }
            if ("java.time.Instant".equals(type.toString())) {
                needsInstant = true;
            } else if (type.getKind() == TypeKind.DECLARED) {
                Element el = processingEnv.getTypeUtils().asElement(type);
                if (el != null && el.getKind() == ElementKind.ENUM) {
                    needsEnum = true;
                }
            }
            String ordinalField = "c" + ordinalIndex++;
            String ordinalExpression = readExpression(type, ordinalField);
            components.add(new ComponentModel(quoted, ordinalField, expression, ordinalExpression));
        }

        try {
            JavaFileObject source = processingEnv.getFiler().createSourceFile(generatedName, record);
            try (Writer writer = source.openWriter()) {
                writer.write("package " + packageName + ";\n\n");
                writer.write("public final class " + simpleName + " {\n");
                writer.write("    private " + simpleName + "() {}\n\n");
                writer.write("    public static " + record.getQualifiedName()
                        + " map(java.sql.ResultSet row) throws java.sql.SQLException {\n");
                writer.write("        return new " + record.getQualifiedName() + "(\n");
                for (int index = 0; index < components.size(); index++) {
                    writer.write("                " + components.get(index).expression()
                            + (index + 1 == components.size() ? "\n" : ",\n"));
                }
                writer.write("        );\n");
                writer.write("    }\n\n");
                writer.write("    public static Cursor cursor(java.sql.ResultSet row) throws java.sql.SQLException {\n");
                writer.write("        return new Cursor(row);\n");
                writer.write("    }\n\n");
                writer.write("    public static java.util.List<" + record.getQualifiedName()
                        + "> mapAll(java.sql.ResultSet rows, int maxRows) throws java.sql.SQLException {\n");
                writer.write("        if (!rows.next()) return new java.util.ArrayList<>(0);\n");
                writer.write("        Cursor cursor = new Cursor(rows);\n");
                writer.write("        java.util.List<" + record.getQualifiedName()
                        + "> result = new java.util.ArrayList<>(java.lang.Math.min(java.lang.Math.max(maxRows, 1), 64));\n");
                writer.write("        do {\n");
                writer.write("            result.add(cursor.map(rows));\n");
                writer.write("        } while (rows.next());\n");
                writer.write("        return result;\n");
                writer.write("    }\n\n");
                writer.write("    public static final class Cursor {\n");
                for (ComponentModel component : components) {
                    writer.write("        private final int " + component.ordinalField() + ";\n");
                }
                writer.write("\n        public Cursor(java.sql.ResultSet row) throws java.sql.SQLException {\n");
                for (ComponentModel component : components) {
                    writer.write("            this." + component.ordinalField()
                            + " = row.findColumn(" + component.quotedColumn() + ");\n");
                }
                writer.write("        }\n\n");
                writer.write("        public " + record.getQualifiedName()
                        + " map(java.sql.ResultSet row) throws java.sql.SQLException {\n");
                writer.write("            return new " + record.getQualifiedName() + "(\n");
                for (int index = 0; index < components.size(); index++) {
                    writer.write("                    " + components.get(index).ordinalExpression()
                            + (index + 1 == components.size() ? "\n" : ",\n"));
                }
                writer.write("            );\n");
                writer.write("        }\n");
                writer.write("    }\n");
                if (needsInstant) {
                    writer.write("\n    private static java.time.Instant instant(java.sql.ResultSet row, String column)"
                            + " throws java.sql.SQLException {\n");
                    writer.write("        java.sql.Timestamp value = row.getTimestamp(column);\n");
                    writer.write("        return value == null ? null : value.toInstant();\n");
                    writer.write("    }\n\n");
                    writer.write("    private static java.time.Instant instant(java.sql.ResultSet row, int column)"
                            + " throws java.sql.SQLException {\n");
                    writer.write("        java.sql.Timestamp value = row.getTimestamp(column);\n");
                    writer.write("        return value == null ? null : value.toInstant();\n");
                    writer.write("    }\n");
                }
                if (needsEnum) {
                    writer.write("\n    private static <E extends java.lang.Enum<E>> E enumValue("
                            + "java.sql.ResultSet row, String column, Class<E> type) throws java.sql.SQLException {\n");
                    writer.write("        String value = row.getString(column);\n");
                    writer.write("        return value == null ? null : java.lang.Enum.valueOf(type, value);\n");
                    writer.write("    }\n\n");
                    writer.write("    private static <E extends java.lang.Enum<E>> E enumValue("
                            + "java.sql.ResultSet row, int column, Class<E> type) throws java.sql.SQLException {\n");
                    writer.write("        String value = row.getString(column);\n");
                    writer.write("        return value == null ? null : java.lang.Enum.valueOf(type, value);\n");
                    writer.write("    }\n");
                }
                writer.write("}\n");
            }
        } catch (IOException failure) {
            error(record, "Failed to generate JDBC mapper: " + failure.getMessage());
        }
    }

    private String readExpression(TypeMirror type, String columnArg) {
        TypeKind kind = type.getKind();
        if (kind == TypeKind.BYTE) return "row.getByte(" + columnArg + ")";
        if (kind == TypeKind.SHORT) return "row.getShort(" + columnArg + ")";
        if (kind == TypeKind.INT) return "row.getInt(" + columnArg + ")";
        if (kind == TypeKind.LONG) return "row.getLong(" + columnArg + ")";
        if (kind == TypeKind.FLOAT) return "row.getFloat(" + columnArg + ")";
        if (kind == TypeKind.DOUBLE) return "row.getDouble(" + columnArg + ")";
        if (kind == TypeKind.BOOLEAN) return "row.getBoolean(" + columnArg + ")";
        if (kind == TypeKind.CHAR) return "row.getString(" + columnArg + ").charAt(0)";

        String name = type.toString();
        return switch (name) {
            case "java.lang.String" -> "row.getString(" + columnArg + ")";
            case "java.lang.Byte" -> "(java.lang.Byte) row.getObject(" + columnArg + ")";
            case "java.lang.Short" -> "(java.lang.Short) row.getObject(" + columnArg + ")";
            case "java.lang.Integer" -> "(java.lang.Integer) row.getObject(" + columnArg + ")";
            case "java.lang.Long" -> "(java.lang.Long) row.getObject(" + columnArg + ")";
            case "java.lang.Float" -> "(java.lang.Float) row.getObject(" + columnArg + ")";
            case "java.lang.Double" -> "(java.lang.Double) row.getObject(" + columnArg + ")";
            case "java.lang.Boolean" -> "(java.lang.Boolean) row.getObject(" + columnArg + ")";
            case "java.math.BigDecimal" -> "row.getBigDecimal(" + columnArg + ")";
            case "java.time.Instant" -> "instant(row, " + columnArg + ")";
            case "java.time.LocalDate" -> "row.getObject(" + columnArg + ", java.time.LocalDate.class)";
            case "java.time.LocalDateTime" -> "row.getObject(" + columnArg + ", java.time.LocalDateTime.class)";
            case "java.time.OffsetDateTime" -> "row.getObject(" + columnArg + ", java.time.OffsetDateTime.class)";
            case "java.util.UUID" -> "row.getObject(" + columnArg + ", java.util.UUID.class)";
            default -> enumExpression(type, columnArg);
        };
    }

    private String enumExpression(TypeMirror type, String columnArg) {
        Element element = processingEnv.getTypeUtils().asElement(type);
        if (element != null && element.getKind() == ElementKind.ENUM) {
            return "enumValue(row, " + columnArg + ", " + type + ".class)";
        }
        return null;
    }

    private String columnName(RecordComponentElement component) {
        for (AnnotationMirror mirror : component.getAnnotationMirrors()) {
            if (!mirror.getAnnotationType().toString().equals(COLUMN)) {
                continue;
            }
            Map<? extends ExecutableElement, ? extends AnnotationValue> values =
                    processingEnv.getElementUtils().getElementValuesWithDefaults(mirror);
            for (Map.Entry<? extends ExecutableElement, ? extends AnnotationValue> entry : values.entrySet()) {
                if (entry.getKey().getSimpleName().contentEquals("value")) {
                    String value = entry.getValue().getValue().toString();
                    if (!value.isBlank()) {
                        return value;
                    }
                }
            }
        }
        return snakeCase(component.getSimpleName().toString());
    }

    private static String snakeCase(String value) {
        StringBuilder result = new StringBuilder(value.length() + 4);
        for (int index = 0; index < value.length(); index++) {
            char current = value.charAt(index);
            if (Character.isUpperCase(current)) {
                if (index > 0) result.append('_');
                result.append(Character.toLowerCase(current));
            } else {
                result.append(current);
            }
        }
        return result.toString();
    }

    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private void error(Element element, String message) {
        processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR, message, element);
    }

    private record ComponentModel(
            String quotedColumn,
            String ordinalField,
            String expression,
            String ordinalExpression
    ) {}
}
