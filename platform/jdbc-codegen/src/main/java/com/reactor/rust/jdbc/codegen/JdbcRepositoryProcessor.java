package com.reactor.rust.jdbc.codegen;

import com.reactor.rust.jdbc.JdbcRepository;
import com.reactor.rust.jdbc.Modifying;
import com.reactor.rust.jdbc.Param;
import com.reactor.rust.jdbc.Query;
import com.reactor.rust.jdbc.Transactional;

import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.RoundEnvironment;
import javax.annotation.processing.SupportedAnnotationTypes;
import javax.annotation.processing.SupportedSourceVersion;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.PackageElement;
import javax.lang.model.element.RecordComponentElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.tools.Diagnostic;
import javax.tools.JavaFileObject;
import java.io.IOException;
import java.io.Writer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Zero-reflection compile-time annotation processor for {@link JdbcRepository} interfaces
 * and {@link Transactional} service classes.
 *
 * <ul>
 *   <li>Parses and validates named {@code :param} SQL placeholders at build time (ignoring SQL
 *       string literals and PostgreSQL {@code ::type} casts).</li>
 *   <li>Generates direct ordinal-bound {@code ResultSet} record mappers and {@code JdbcSession}
 *       calls with zero runtime reflection or dynamic proxies.</li>
 *   <li>Generates compile-time {@code _Transactional} subclasses wrapping {@code @Transactional}
 *       methods in {@code JdbcTransactionScope.execute(...)}, rejecting private/final/static
 *       methods at compile time instead of failing silently at runtime.</li>
 * </ul>
 */
@SupportedAnnotationTypes({
        "com.reactor.rust.jdbc.JdbcRepository",
        "com.reactor.rust.jdbc.Transactional"
})
@SupportedSourceVersion(SourceVersion.RELEASE_21)
public final class JdbcRepositoryProcessor extends AbstractProcessor {

    private final Set<String> generatedTypes = new LinkedHashSet<>();

    @Override
    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment roundEnv) {
        if (roundEnv.processingOver()) return false;
        for (Element elem : roundEnv.getElementsAnnotatedWith(JdbcRepository.class)) {
            if (elem.getKind() != ElementKind.INTERFACE) {
                error(elem, "@JdbcRepository can only be applied to an interface");
                continue;
            }
            processRepository((TypeElement) elem);
        }

        Map<TypeElement, List<ExecutableElement>> txClasses = new LinkedHashMap<>();
        for (Element elem : roundEnv.getElementsAnnotatedWith(Transactional.class)) {
            if (elem.getKind() == ElementKind.METHOD) {
                ExecutableElement method = (ExecutableElement) elem;
                Element enclosing = method.getEnclosingElement();
                if (enclosing instanceof TypeElement owner && owner.getKind() == ElementKind.CLASS) {
                    txClasses.computeIfAbsent(owner, k -> new ArrayList<>()).add(method);
                }
            } else if (elem.getKind() == ElementKind.CLASS) {
                TypeElement owner = (TypeElement) elem;
                for (Element enclosed : owner.getEnclosedElements()) {
                    if (enclosed.getKind() == ElementKind.METHOD) {
                        ExecutableElement m = (ExecutableElement) enclosed;
                        if (!m.getModifiers().contains(Modifier.PRIVATE)
                                && !m.getModifiers().contains(Modifier.STATIC)
                                && !m.getModifiers().contains(Modifier.FINAL)) {
                            txClasses.computeIfAbsent(owner, k -> new ArrayList<>()).add(m);
                        }
                    }
                }
            }
        }
        for (Map.Entry<TypeElement, List<ExecutableElement>> entry : txClasses.entrySet()) {
            processTransactionalClass(entry.getKey(), entry.getValue());
        }
        return false;
    }

    private void processRepository(TypeElement iface) {
        String pkg = packageName(iface);
        String implSimple = iface.getSimpleName() + "_ReactorJdbcImpl";
        String fqn = pkg.isEmpty() ? implSimple : pkg + "." + implSimple;
        if (!generatedTypes.add(fqn)) return;

        StringBuilder sb = new StringBuilder(2048);
        if (!pkg.isEmpty()) sb.append("package ").append(pkg).append(";\n\n");
        sb.append("import com.reactor.rust.jdbc.JdbcSession;\n");
        sb.append("import com.reactor.rust.jdbc.JdbcTransactionScope;\n");
        sb.append("import com.reactor.rust.jdbc.JdbcTransactions;\n");
        sb.append("import java.sql.ResultSet;\n");
        sb.append("import java.sql.SQLException;\n");
        sb.append("import java.util.List;\n");
        sb.append("import java.util.Optional;\n\n");
        sb.append("/** Compile-time generated zero-reflection repository for ").append(iface.getQualifiedName()).append(". */\n");
        sb.append("public final class ").append(implSimple).append(" implements ").append(iface.getQualifiedName()).append(" {\n");
        sb.append("    private final JdbcTransactions transactions;\n\n");
        sb.append("    public ").append(implSimple).append("(JdbcTransactions transactions) {\n");
        sb.append("        this.transactions = java.util.Objects.requireNonNull(transactions, \"transactions\");\n");
        sb.append("    }\n\n");

        boolean ok = true;
        int sqlIdx = 0;
        for (Element enclosed : iface.getEnclosedElements()) {
            if (enclosed.getKind() != ElementKind.METHOD) continue;
            ExecutableElement method = (ExecutableElement) enclosed;
            if (method.isDefault() || method.getModifiers().contains(Modifier.STATIC)) continue;
            Query query = method.getAnnotation(Query.class);
            if (query == null) {
                error(method, "@JdbcRepository method '" + method.getSimpleName() + "' requires @Query");
                ok = false;
                continue;
            }
            ParsedSql parsed = parseNamedSql(query.value());
            Map<String, VariableElement> params = collectParams(method);
            for (String needed : parsed.paramOrder()) {
                if (!params.containsKey(needed)) {
                    error(method, "SQL placeholder ':" + needed + "' has no matching parameter on " + method.getSimpleName());
                    ok = false;
                }
            }
            if (!ok) continue;
            String sqlConst = "SQL_" + (sqlIdx++);
            sb.append("    private static final String ").append(sqlConst).append(" = ")
              .append(javaLiteral(parsed.jdbcSql())).append(";\n\n");
            ok &= emitRepositoryMethod(sb, method, query, parsed, params, sqlConst);
        }
        sb.append("}\n");
        if (ok) {
            writeSource(fqn, sb.toString(), iface);
        }
    }

    private boolean emitRepositoryMethod(
            StringBuilder sb,
            ExecutableElement method,
            Query query,
            ParsedSql parsed,
            Map<String, VariableElement> paramMap,
            String sqlConst) {
        TypeMirror ret = method.getReturnType();
        boolean modifying = method.getAnnotation(Modifying.class) != null;

        sb.append("    @Override\n    public ").append(ret).append(' ').append(method.getSimpleName()).append('(');
        List<? extends VariableElement> params = method.getParameters();
        for (int i = 0; i < params.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(params.get(i).asType()).append(' ').append(params.get(i).getSimpleName());
        }
        sb.append(") {\n");

        String binderExpr = buildBinderLambda(parsed.paramOrder(), paramMap);
        if (modifying) {
            boolean isVoid = ret.getKind() == TypeKind.VOID;
            boolean isInt = ret.getKind() == TypeKind.INT || ret.toString().equals("java.lang.Integer");
            if (!isVoid && !isInt) {
                error(method, "@Modifying method must return int, Integer, or void");
                return false;
            }
            sb.append("        int updated = JdbcTransactionScope.withSession(transactions, false, ")
              .append(query.timeoutSeconds()).append(", session -> session.update(")
              .append(sqlConst).append(", ").append(binderExpr).append("));\n");
            if (!isVoid) sb.append("        return updated;\n");
            sb.append("    }\n\n");
            return true;
        }

        // Query method: support List<T>, Optional<T>, direct record T, or scalar T
        String retStr = ret.toString();
        if (ret instanceof DeclaredType dt && isRawType(dt, "java.util.List") && dt.getTypeArguments().size() == 1) {
            TypeMirror elemType = dt.getTypeArguments().get(0);
            String mapperExpr = buildRowMapperExpr(method, elemType);
            if (mapperExpr == null) return false;
            sb.append("        return JdbcTransactionScope.withSession(transactions, true, ")
              .append(query.timeoutSeconds()).append(", session -> session.query(")
              .append(sqlConst).append(", ").append(binderExpr).append(", ")
              .append(mapperExpr).append(", ").append(query.maxRows()).append("));\n");
        } else if (ret instanceof DeclaredType dt && isRawType(dt, "java.util.Optional") && dt.getTypeArguments().size() == 1) {
            TypeMirror elemType = dt.getTypeArguments().get(0);
            String mapperExpr = buildRowMapperExpr(method, elemType);
            if (mapperExpr == null) return false;
            sb.append("        ").append(elemType).append(" found = JdbcTransactionScope.withSession(transactions, true, ")
              .append(query.timeoutSeconds()).append(", session -> session.queryOne(")
              .append(sqlConst).append(", ").append(binderExpr).append(", ")
              .append(mapperExpr).append(", null));\n");
            sb.append("        return Optional.ofNullable(found);\n");
        } else {
            String mapperExpr = buildRowMapperExpr(method, ret);
            if (mapperExpr == null) return false;
            String missingVal = defaultMissingValue(ret);
            sb.append("        return JdbcTransactionScope.withSession(transactions, true, ")
              .append(query.timeoutSeconds()).append(", session -> session.queryOne(")
              .append(sqlConst).append(", ").append(binderExpr).append(", ")
              .append(mapperExpr).append(", ").append(missingVal).append("));\n");
        }
        sb.append("    }\n\n");
        return true;
    }

    private String buildRowMapperExpr(ExecutableElement method, TypeMirror type) {
        String scalar = scalarGetter(type, "1");
        if (scalar != null) {
            return "rs -> " + scalar;
        }
        if (type instanceof DeclaredType dt && dt.asElement() instanceof TypeElement te
                && te.getKind() == ElementKind.RECORD) {
            List<? extends RecordComponentElement> comps = te.getRecordComponents();
            StringBuilder m = new StringBuilder();
            m.append("rs -> new ").append(te.getQualifiedName()).append("(");
            for (int i = 0; i < comps.size(); i++) {
                if (i > 0) m.append(", ");
                RecordComponentElement rc = comps.get(i);
                String colName = toSnakeCase(rc.getSimpleName().toString());
                String colExpr = javaLiteral(colName);
                String getter = scalarGetter(rc.asType(), colExpr);
                if (getter == null) {
                    error(method, "Unsupported record component JDBC type: " + rc.asType() + " on " + te.getQualifiedName());
                    return null;
                }
                m.append(getter);
            }
            m.append(')');
            return m.toString();
        }
        error(method, "Unsupported @Query return element type (use a Java record or scalar): " + type);
        return null;
    }

    private static String scalarGetter(TypeMirror type, String colArg) {
        return switch (type.toString()) {
            case "long" -> "rs.getLong(" + colArg + ")";
            case "java.lang.Long" -> "((rs.getObject(" + colArg + ") == null) ? null : rs.getLong(" + colArg + "))";
            case "int" -> "rs.getInt(" + colArg + ")";
            case "java.lang.Integer" -> "((rs.getObject(" + colArg + ") == null) ? null : rs.getInt(" + colArg + "))";
            case "boolean" -> "rs.getBoolean(" + colArg + ")";
            case "java.lang.Boolean" -> "((rs.getObject(" + colArg + ") == null) ? null : rs.getBoolean(" + colArg + "))";
            case "double" -> "rs.getDouble(" + colArg + ")";
            case "java.lang.Double" -> "((rs.getObject(" + colArg + ") == null) ? null : rs.getDouble(" + colArg + "))";
            case "java.lang.String" -> "rs.getString(" + colArg + ")";
            case "java.math.BigDecimal" -> "rs.getBigDecimal(" + colArg + ")";
            case "byte[]" -> "rs.getBytes(" + colArg + ")";
            case "java.time.Instant" -> "(rs.getTimestamp(" + colArg + ") == null ? null : rs.getTimestamp(" + colArg + ").toInstant())";
            case "java.time.LocalDate" -> "(rs.getDate(" + colArg + ") == null ? null : rs.getDate(" + colArg + ").toLocalDate())";
            case "java.time.LocalDateTime" -> "(rs.getTimestamp(" + colArg + ") == null ? null : rs.getTimestamp(" + colArg + ").toLocalDateTime())";
            default -> null;
        };
    }

    private static String defaultMissingValue(TypeMirror type) {
        return switch (type.getKind()) {
            case LONG -> "0L";
            case INT -> "0";
            case DOUBLE -> "0.0d";
            case BOOLEAN -> "false";
            default -> "null";
        };
    }

    private static String buildBinderLambda(List<String> paramOrder, Map<String, VariableElement> paramMap) {
        if (paramOrder.isEmpty()) return "ps -> {}";
        StringBuilder b = new StringBuilder("ps -> { ");
        for (int i = 0; i < paramOrder.size(); i++) {
            VariableElement ve = paramMap.get(paramOrder.get(i));
            int pos = i + 1;
            String pname = ve.getSimpleName().toString();
            String t = ve.asType().toString();
            switch (t) {
                case "long" -> b.append("ps.setLong(").append(pos).append(", ").append(pname).append("); ");
                case "int" -> b.append("ps.setInt(").append(pos).append(", ").append(pname).append("); ");
                case "boolean" -> b.append("ps.setBoolean(").append(pos).append(", ").append(pname).append("); ");
                case "double" -> b.append("ps.setDouble(").append(pos).append(", ").append(pname).append("); ");
                case "java.lang.String" -> b.append("ps.setString(").append(pos).append(", ").append(pname).append("); ");
                case "java.math.BigDecimal" -> b.append("ps.setBigDecimal(").append(pos).append(", ").append(pname).append("); ");
                case "byte[]" -> b.append("ps.setBytes(").append(pos).append(", ").append(pname).append("); ");
                case "java.time.Instant" -> b.append("ps.setTimestamp(").append(pos).append(", ").append(pname).append(" == null ? null : java.sql.Timestamp.from(").append(pname).append(")); ");
                default -> b.append("ps.setObject(").append(pos).append(", ").append(pname).append("); ");
            }
        }
        return b.append('}').toString();
    }

    private void processTransactionalClass(TypeElement owner, List<ExecutableElement> methods) {
        if (owner.getModifiers().contains(Modifier.FINAL)) {
            error(owner, "@Transactional class '" + owner.getSimpleName() + "' cannot be final (compile-time subclass wrapper required)");
            return;
        }
        String pkg = packageName(owner);
        String genSimple = owner.getSimpleName() + "_Transactional";
        String fqn = pkg.isEmpty() ? genSimple : pkg + "." + genSimple;
        if (!generatedTypes.add(fqn)) return;

        ExecutableElement ctor = findPreferredConstructor(owner);
        if (ctor == null) {
            error(owner, "@Transactional class '" + owner.getSimpleName() + "' requires an accessible constructor");
            return;
        }

        boolean ok = true;
        for (ExecutableElement m : methods) {
            if (m.getModifiers().contains(Modifier.PRIVATE)
                    || m.getModifiers().contains(Modifier.STATIC)
                    || m.getModifiers().contains(Modifier.FINAL)) {
                error(m, "@Transactional method '" + m.getSimpleName() + "' cannot be private, static, or final");
                ok = false;
            }
        }
        if (!ok) return;

        StringBuilder sb = new StringBuilder(1536);
        if (!pkg.isEmpty()) sb.append("package ").append(pkg).append(";\n\n");
        sb.append("import com.reactor.rust.jdbc.JdbcTransactionScope;\n");
        sb.append("import com.reactor.rust.jdbc.JdbcTransactions;\n");
        sb.append("import java.sql.Connection;\n\n");
        sb.append("/** Compile-time zero-proxy @Transactional wrapper for ").append(owner.getQualifiedName()).append(". */\n");
        sb.append("public final class ").append(genSimple).append(" extends ").append(owner.getQualifiedName()).append(" {\n");
        sb.append("    private final JdbcTransactions _reactorTransactions;\n\n");

        // Constructor forwarding super params + JdbcTransactions
        sb.append("    public ").append(genSimple).append("(JdbcTransactions _reactorTransactions");
        List<? extends VariableElement> ctorParams = ctor.getParameters();
        for (VariableElement p : ctorParams) {
            sb.append(", ").append(p.asType()).append(' ').append(p.getSimpleName());
        }
        sb.append(") {\n        super(");
        for (int i = 0; i < ctorParams.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(ctorParams.get(i).getSimpleName());
        }
        sb.append(");\n        this._reactorTransactions = java.util.Objects.requireNonNull(_reactorTransactions, \"transactions\");\n    }\n\n");

        Transactional classTx = owner.getAnnotation(Transactional.class);
        Set<String> emittedSigs = new LinkedHashSet<>();
        for (ExecutableElement m : methods) {
            String sigKey = m.getSimpleName() + ":" + m.getParameters().size();
            if (!emittedSigs.add(sigKey)) continue;
            Transactional tx = m.getAnnotation(Transactional.class);
            if (tx == null) tx = classTx;
            int isolation = tx.isolation() == 0 ? java.sql.Connection.TRANSACTION_READ_COMMITTED : tx.isolation();

            sb.append("    @Override\n    public ").append(m.getReturnType()).append(' ').append(m.getSimpleName()).append('(');
            List<? extends VariableElement> mParams = m.getParameters();
            for (int i = 0; i < mParams.size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append(mParams.get(i).asType()).append(' ').append(mParams.get(i).getSimpleName());
            }
            sb.append(") {\n");
            sb.append("        JdbcTransactions.Options _opts = new JdbcTransactions.Options(")
              .append(tx.readOnly()).append(", ").append(isolation).append(", ").append(tx.timeoutSeconds()).append(");\n");

            StringBuilder call = new StringBuilder("super.").append(m.getSimpleName()).append('(');
            for (int i = 0; i < mParams.size(); i++) {
                if (i > 0) call.append(", ");
                call.append(mParams.get(i).getSimpleName());
            }
            call.append(')');

            if (m.getReturnType().getKind() == TypeKind.VOID) {
                sb.append("        JdbcTransactionScope.execute(_reactorTransactions, _opts, () -> { ")
                  .append(call).append("; return null; });\n");
            } else {
                sb.append("        return JdbcTransactionScope.execute(_reactorTransactions, _opts, () -> ")
                  .append(call).append(");\n");
            }
            sb.append("    }\n\n");
        }
        sb.append("}\n");
        writeSource(fqn, sb.toString(), owner);
    }

    private static ExecutableElement findPreferredConstructor(TypeElement owner) {
        ExecutableElement fallback = null;
        for (Element e : owner.getEnclosedElements()) {
            if (e.getKind() == ElementKind.CONSTRUCTOR && !e.getModifiers().contains(Modifier.PRIVATE)) {
                ExecutableElement c = (ExecutableElement) e;
                if (c.getModifiers().contains(Modifier.PUBLIC)) return c;
                fallback = c;
            }
        }
        return fallback;
    }

    private static Map<String, VariableElement> collectParams(ExecutableElement method) {
        Map<String, VariableElement> map = new LinkedHashMap<>();
        for (VariableElement p : method.getParameters()) {
            Param ann = p.getAnnotation(Param.class);
            String name = (ann != null && !ann.value().isBlank()) ? ann.value().trim() : p.getSimpleName().toString();
            map.put(name, p);
        }
        return map;
    }

    record ParsedSql(String jdbcSql, List<String> paramOrder) {}

    /** Converts `:name` placeholders to `?` while skipping `'...'` literals and PostgreSQL `::cast`. */
    static ParsedSql parseNamedSql(String sql) {
        StringBuilder out = new StringBuilder(sql.length());
        List<String> order = new ArrayList<>();
        boolean inQuote = false;
        int n = sql.length();
        for (int i = 0; i < n; i++) {
            char c = sql.charAt(i);
            if (c == '\'') {
                inQuote = !inQuote;
                out.append(c);
            } else if (!inQuote && c == ':') {
                // Skip PostgreSQL :: cast
                if (i + 1 < n && sql.charAt(i + 1) == ':') {
                    out.append("::");
                    i++;
                } else if (i + 1 < n && Character.isJavaIdentifierStart(sql.charAt(i + 1))) {
                    int start = i + 1;
                    int end = start + 1;
                    while (end < n && (Character.isJavaIdentifierPart(sql.charAt(end)))) end++;
                    order.add(sql.substring(start, end));
                    out.append('?');
                    i = end - 1;
                } else {
                    out.append(c);
                }
            } else {
                out.append(c);
            }
        }
        return new ParsedSql(out.toString(), order);
    }

    static String toSnakeCase(String camel) {
        StringBuilder sb = new StringBuilder(camel.length() + 4);
        for (int i = 0; i < camel.length(); i++) {
            char c = camel.charAt(i);
            if (Character.isUpperCase(c) && i > 0) sb.append('_');
            sb.append(Character.toLowerCase(c));
        }
        return sb.toString();
    }

    private boolean isRawType(DeclaredType dt, String fqn) {
        return dt.asElement() instanceof TypeElement te && te.getQualifiedName().contentEquals(fqn);
    }

    private String packageName(TypeElement type) {
        PackageElement pkg = processingEnv.getElementUtils().getPackageOf(type);
        return pkg == null || pkg.isUnnamed() ? "" : pkg.getQualifiedName().toString();
    }

    private static String javaLiteral(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r") + "\"";
    }

    private void writeSource(String fqn, String source, Element origin) {
        try {
            JavaFileObject file = processingEnv.getFiler().createSourceFile(fqn, origin);
            try (Writer w = file.openWriter()) {
                w.write(source);
            }
        } catch (IOException e) {
            error(origin, "Failed to write generated source " + fqn + ": " + e.getMessage());
        }
    }

    private void error(Element elem, String msg) {
        processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR, msg, elem);
    }
}
