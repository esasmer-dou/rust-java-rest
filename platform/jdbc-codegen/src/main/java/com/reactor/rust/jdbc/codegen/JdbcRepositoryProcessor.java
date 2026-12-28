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
 * Zero-reflection, zero-lambda compile-time annotation processor for {@link JdbcRepository}
 * interfaces and {@link Transactional} service classes.
 *
 * <ul>
 *   <li>Parses and validates named {@code :param} SQL placeholders at build time (ignoring SQL
 *       string literals and PostgreSQL {@code ::type} casts).</li>
 *   <li>Emits direct {@code PreparedStatement} + {@code ResultSet} code with ZERO synthetic
 *       lambda classes ({@code $$Lambda}/{@code LambdaForm}) and zero capturing-lambda heap
 *       allocations per call.</li>
 *   <li>Resolves explicit {@code SELECT col1, col2, ... FROM ...} projections at compile time to
 *       emit constant ordinal getters ({@code _rs.getLong(1)}, {@code _rs.getString(2)}) with
 *       single-read {@code _rs.wasNull()} nullable handling; falls back to one-time per-ResultSet
 *       {@code findColumn} binding for {@code SELECT *} queries.</li>
 *   <li>Supports compile-time batched {@code @Modifying} methods taking {@code List<Record>} in
 *       256-row chunks with zero lambdas.</li>
 *   <li>Generates zero-lambda {@code _Transactional} subclasses using {@code JdbcTransactionScope.enter(...)},
 *       rejecting private/final/static methods at compile time.</li>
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

        StringBuilder sb = new StringBuilder(4096);
        if (!pkg.isEmpty()) sb.append("package ").append(pkg).append(";\n\n");
        sb.append("import com.reactor.rust.jdbc.JdbcSession;\n");
        sb.append("import com.reactor.rust.jdbc.JdbcTransactionScope;\n");
        sb.append("import com.reactor.rust.jdbc.JdbcTransactions;\n");
        sb.append("import java.sql.PreparedStatement;\n");
        sb.append("import java.sql.ResultSet;\n");
        sb.append("import java.sql.SQLException;\n");
        sb.append("import java.util.ArrayList;\n");
        sb.append("import java.util.List;\n");
        sb.append("import java.util.Optional;\n\n");
        sb.append("/** Compile-time generated zero-reflection, zero-lambda repository for ")
          .append(iface.getQualifiedName()).append(". */\n");
        sb.append("public final class ").append(implSimple).append(" implements ").append(iface.getQualifiedName()).append(" {\n");
        sb.append("    private final JdbcTransactions transactions;\n\n");
        sb.append("    public ").append(implSimple).append("(JdbcTransactions transactions) {\n");
        sb.append("        this.transactions = java.util.Objects.requireNonNull(transactions, \"transactions\");\n");
        sb.append("    }\n\n");

        boolean ok = true;
        int methodIdx = 0;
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
            boolean modifying = method.getAnnotation(Modifying.class) != null;
            int idx = methodIdx++;
            String sqlConst = "SQL_" + idx;

            TypeElement batchRecord = modifying ? detectBatchRecordParam(method) : null;
            if (batchRecord != null) {
                Map<String, RecordComponentElement> compMap = collectRecordComponents(batchRecord);
                boolean batchOk = true;
                for (String needed : parsed.paramOrder()) {
                    if (!compMap.containsKey(needed)) {
                        error(method, "SQL placeholder ':" + needed + "' has no matching component on record "
                                + batchRecord.getQualifiedName());
                        batchOk = false;
                    }
                }
                if (!batchOk) {
                    ok = false;
                    continue;
                }
                sb.append("    private static final String ").append(sqlConst).append(" = ")
                  .append(javaLiteral(parsed.jdbcSql())).append(";\n\n");
                ok &= emitBatchModifyingMethod(sb, method, query, parsed, batchRecord, compMap, sqlConst);
                continue;
            }

            Map<String, VariableElement> params = collectParams(method);
            boolean paramsOk = true;
            for (String needed : parsed.paramOrder()) {
                if (!params.containsKey(needed)) {
                    error(method, "SQL placeholder ':" + needed + "' has no matching parameter on " + method.getSimpleName());
                    paramsOk = false;
                }
            }
            if (!paramsOk) {
                ok = false;
                continue;
            }
            sb.append("    private static final String ").append(sqlConst).append(" = ")
              .append(javaLiteral(parsed.jdbcSql())).append(";\n\n");
            ok &= emitRepositoryMethod(sb, method, query, parsed, params, sqlConst);
        }

        emitResultSetHelpers(sb);
        sb.append("}\n");
        if (ok) {
            writeSource(fqn, sb.toString(), iface);
        }
    }

    private TypeElement detectBatchRecordParam(ExecutableElement method) {
        List<? extends VariableElement> params = method.getParameters();
        if (params.size() != 1) return null;
        if (params.get(0).asType() instanceof DeclaredType dt
                && isRawType(dt, "java.util.List")
                && dt.getTypeArguments().size() == 1
                && dt.getTypeArguments().get(0) instanceof DeclaredType elemDt
                && elemDt.asElement() instanceof TypeElement te
                && te.getKind() == ElementKind.RECORD) {
            return te;
        }
        return null;
    }

    private static Map<String, RecordComponentElement> collectRecordComponents(TypeElement recordType) {
        Map<String, RecordComponentElement> map = new LinkedHashMap<>();
        for (RecordComponentElement rc : recordType.getRecordComponents()) {
            String name = rc.getSimpleName().toString();
            map.put(name, rc);
            map.putIfAbsent(toSnakeCase(name), rc);
        }
        return map;
    }

    private boolean emitBatchModifyingMethod(
            StringBuilder sb,
            ExecutableElement method,
            Query query,
            ParsedSql parsed,
            TypeElement recordType,
            Map<String, RecordComponentElement> compMap,
            String sqlConst) {
        TypeMirror ret = method.getReturnType();
        boolean isVoid = ret.getKind() == TypeKind.VOID;
        boolean isInt = ret.getKind() == TypeKind.INT || ret.toString().equals("java.lang.Integer");
        if (!isVoid && !isInt) {
            error(method, "@Modifying batch method must return int, Integer, or void");
            return false;
        }
        VariableElement listParam = method.getParameters().get(0);
        String listName = listParam.getSimpleName().toString();
        sb.append("    @Override\n    public ").append(ret).append(' ').append(method.getSimpleName())
          .append('(').append(listParam.asType()).append(' ').append(listName).append(") {\n");
        sb.append("        if (").append(listName).append(" == null || ").append(listName).append(".isEmpty()) ")
          .append(isVoid ? "return;\n" : "return 0;\n");
        sb.append("        JdbcTransactionScope.TxHandle _tx = JdbcTransactionScope.enterSession(transactions, false, ")
          .append(query.timeoutSeconds()).append(");\n");
        sb.append("        try (PreparedStatement _ps = _tx.session().openStatement(").append(sqlConst).append(")) {\n");
        sb.append("            int _total = 0;\n");
        sb.append("            int _pending = 0;\n");
        sb.append("            for (int _i = 0, _n = ").append(listName).append(".size(); _i < _n; _i++) {\n");
        sb.append("                ").append(recordType.getQualifiedName()).append(" _item = ")
          .append(listName).append(".get(_i);\n");
        for (int i = 0; i < parsed.paramOrder().size(); i++) {
            RecordComponentElement rc = compMap.get(parsed.paramOrder().get(i));
            sb.append("                ");
            appendBindStatement(sb, "_ps", i + 1, "_item." + rc.getSimpleName() + "()", rc.asType().toString());
            sb.append('\n');
        }
        sb.append("                _ps.addBatch();\n");
        sb.append("                if (++_pending == 256) {\n");
        sb.append("                    _total += JdbcSession.sumBatchCounts(_ps.executeBatch());\n");
        sb.append("                    _pending = 0;\n");
        sb.append("                }\n");
        sb.append("            }\n");
        sb.append("            if (_pending > 0) {\n");
        sb.append("                _total += JdbcSession.sumBatchCounts(_ps.executeBatch());\n");
        sb.append("            }\n");
        sb.append("            _tx.commit();\n");
        if (!isVoid) sb.append("            return _total;\n");
        sb.append("        } catch (Throwable _err) {\n");
        sb.append("            throw _tx.fail(_err);\n");
        sb.append("        } finally {\n");
        sb.append("            _tx.close();\n");
        sb.append("        }\n");
        sb.append("    }\n\n");
        return true;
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

        if (modifying) {
            boolean isVoid = ret.getKind() == TypeKind.VOID;
            boolean isInt = ret.getKind() == TypeKind.INT || ret.toString().equals("java.lang.Integer");
            if (!isVoid && !isInt) {
                error(method, "@Modifying method must return int, Integer, or void");
                return false;
            }
            appendMethodSignature(sb, method);
            sb.append("        JdbcTransactionScope.TxHandle _tx = JdbcTransactionScope.enterSession(transactions, false, ")
              .append(query.timeoutSeconds()).append(");\n");
            sb.append("        try (PreparedStatement _ps = _tx.session().openStatement(").append(sqlConst).append(")) {\n");
            appendParamBinds(sb, "            ", parsed.paramOrder(), paramMap);
            sb.append("            int _updated = _ps.executeUpdate();\n");
            sb.append("            _tx.commit();\n");
            if (!isVoid) sb.append("            return _updated;\n");
            sb.append("        } catch (Throwable _err) {\n");
            sb.append("            throw _tx.fail(_err);\n");
            sb.append("        } finally {\n");
            sb.append("            _tx.close();\n");
            sb.append("        }\n");
            sb.append("    }\n\n");
            return true;
        }

        Map<String, Integer> projection = parseSelectProjection(query.value());

        if (ret instanceof DeclaredType dt && isRawType(dt, "java.util.List") && dt.getTypeArguments().size() == 1) {
            TypeMirror elemType = dt.getTypeArguments().get(0);
            RowExpr row = buildRowExpr(method, elemType, projection, true);
            if (row == null) return false;
            int maxRows = Math.max(1, query.maxRows());
            appendMethodSignature(sb, method);
            sb.append("        JdbcTransactionScope.TxHandle _tx = JdbcTransactionScope.enterSession(transactions, true, ")
              .append(query.timeoutSeconds()).append(");\n");
            sb.append("        try (PreparedStatement _ps = _tx.session().openStatement(").append(sqlConst).append(")) {\n");
            sb.append("            _ps.setMaxRows(").append(maxRows).append(");\n");
            appendParamBinds(sb, "            ", parsed.paramOrder(), paramMap);
            sb.append("            List<").append(boxTypeName(elemType)).append("> _out;\n");
            sb.append("            try (ResultSet _rs = _ps.executeQuery()) {\n");
            if (row.dynamicOrdinalInit() != null) {
                sb.append("                if (!_rs.next()) {\n");
                sb.append("                    _out = new ArrayList<>(0);\n");
                sb.append("                } else {\n");
                sb.append(row.dynamicOrdinalInit());
                sb.append("                    _out = new ArrayList<>(").append(Math.min(maxRows, 64)).append(");\n");
                sb.append("                    do {\n");
                sb.append("                        _out.add(").append(row.constructExpr()).append(");\n");
                sb.append("                    } while (_rs.next());\n");
                sb.append("                }\n");
            } else {
                sb.append("                _out = new ArrayList<>(").append(Math.min(maxRows, 64)).append(");\n");
                sb.append("                while (_rs.next()) {\n");
                sb.append("                    _out.add(").append(row.constructExpr()).append(");\n");
                sb.append("                }\n");
            }
            sb.append("            }\n");
            sb.append("            _tx.commit();\n");
            sb.append("            return _out;\n");
            sb.append("        } catch (Throwable _err) {\n");
            sb.append("            throw _tx.fail(_err);\n");
            sb.append("        } finally {\n");
            sb.append("            _tx.close();\n");
            sb.append("        }\n");
            sb.append("    }\n\n");
            return true;
        }

        if (ret instanceof DeclaredType dt && isRawType(dt, "java.util.Optional") && dt.getTypeArguments().size() == 1) {
            TypeMirror elemType = dt.getTypeArguments().get(0);
            RowExpr row = buildRowExpr(method, elemType, projection, false);
            if (row == null) return false;
            appendMethodSignature(sb, method);
            sb.append("        JdbcTransactionScope.TxHandle _tx = JdbcTransactionScope.enterSession(transactions, true, ")
              .append(query.timeoutSeconds()).append(");\n");
            sb.append("        try (PreparedStatement _ps = _tx.session().openStatement(").append(sqlConst).append(")) {\n");
            sb.append("            _ps.setMaxRows(1);\n");
            appendParamBinds(sb, "            ", parsed.paramOrder(), paramMap);
            sb.append("            ").append(elemType).append(" _found = null;\n");
            sb.append("            try (ResultSet _rs = _ps.executeQuery()) {\n");
            sb.append("                if (_rs.next()) {\n");
            sb.append("                    _found = ").append(row.constructExpr()).append(";\n");
            sb.append("                }\n");
            sb.append("            }\n");
            sb.append("            _tx.commit();\n");
            sb.append("            return Optional.ofNullable(_found);\n");
            sb.append("        } catch (Throwable _err) {\n");
            sb.append("            throw _tx.fail(_err);\n");
            sb.append("        } finally {\n");
            sb.append("            _tx.close();\n");
            sb.append("        }\n");
            sb.append("    }\n\n");
            return true;
        }

        RowExpr row = buildRowExpr(method, ret, projection, false);
        if (row == null) return false;
        String missingVal = defaultMissingValue(ret);
        appendMethodSignature(sb, method);
        sb.append("        JdbcTransactionScope.TxHandle _tx = JdbcTransactionScope.enterSession(transactions, true, ")
          .append(query.timeoutSeconds()).append(");\n");
        sb.append("        try (PreparedStatement _ps = _tx.session().openStatement(").append(sqlConst).append(")) {\n");
        sb.append("            _ps.setMaxRows(1);\n");
        appendParamBinds(sb, "            ", parsed.paramOrder(), paramMap);
        sb.append("            ").append(ret).append(" _found = ").append(missingVal).append(";\n");
        sb.append("            try (ResultSet _rs = _ps.executeQuery()) {\n");
        sb.append("                if (_rs.next()) {\n");
        sb.append("                    _found = ").append(row.constructExpr()).append(";\n");
        sb.append("                }\n");
        sb.append("            }\n");
        sb.append("            _tx.commit();\n");
        sb.append("            return _found;\n");
        sb.append("        } catch (Throwable _err) {\n");
        sb.append("            throw _tx.fail(_err);\n");
        sb.append("        } finally {\n");
        sb.append("            _tx.close();\n");
        sb.append("        }\n");
        sb.append("    }\n\n");
        return true;
    }

    private static void appendMethodSignature(StringBuilder sb, ExecutableElement method) {
        sb.append("    @Override\n    public ").append(method.getReturnType()).append(' ').append(method.getSimpleName()).append('(');
        List<? extends VariableElement> params = method.getParameters();
        for (int i = 0; i < params.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(params.get(i).asType()).append(' ').append(params.get(i).getSimpleName());
        }
        sb.append(") {\n");
    }

    private static void appendParamBinds(
            StringBuilder sb,
            String indent,
            List<String> paramOrder,
            Map<String, VariableElement> paramMap) {
        for (int i = 0; i < paramOrder.size(); i++) {
            VariableElement ve = paramMap.get(paramOrder.get(i));
            sb.append(indent);
            appendBindStatement(sb, "_ps", i + 1, ve.getSimpleName().toString(), ve.asType().toString());
            sb.append('\n');
        }
    }

    private record RowExpr(String constructExpr, String dynamicOrdinalInit) {}

    private RowExpr buildRowExpr(
            ExecutableElement method,
            TypeMirror type,
            Map<String, Integer> projection,
            boolean bindOrdinalsOnceForStar) {
        String scalar = scalarGetter(type, "1");
        if (scalar != null) {
            return new RowExpr(scalar, null);
        }
        if (type instanceof DeclaredType dt && dt.asElement() instanceof TypeElement te
                && te.getKind() == ElementKind.RECORD) {
            List<? extends RecordComponentElement> comps = te.getRecordComponents();
            int[] ordinals = resolveComponentOrdinals(comps, projection);
            if (ordinals != null) {
                StringBuilder expr = new StringBuilder();
                expr.append("new ").append(te.getQualifiedName()).append('(');
                for (int i = 0; i < comps.size(); i++) {
                    if (i > 0) expr.append(", ");
                    RecordComponentElement rc = comps.get(i);
                    String getter = scalarGetter(rc.asType(), Integer.toString(ordinals[i]));
                    if (getter == null) {
                        error(method, "Unsupported record component JDBC type: " + rc.asType() + " on " + te.getQualifiedName());
                        return null;
                    }
                    expr.append(getter);
                }
                expr.append(')');
                return new RowExpr(expr.toString(), null);
            }
            if (bindOrdinalsOnceForStar) {
                StringBuilder init = new StringBuilder();
                StringBuilder expr = new StringBuilder();
                expr.append("new ").append(te.getQualifiedName()).append('(');
                for (int i = 0; i < comps.size(); i++) {
                    if (i > 0) expr.append(", ");
                    RecordComponentElement rc = comps.get(i);
                    String colName = toSnakeCase(rc.getSimpleName().toString());
                    init.append("                    final int _c").append(i)
                        .append(" = _rs.findColumn(").append(javaLiteral(colName)).append(");\n");
                    String getter = scalarGetter(rc.asType(), "_c" + i);
                    if (getter == null) {
                        error(method, "Unsupported record component JDBC type: " + rc.asType() + " on " + te.getQualifiedName());
                        return null;
                    }
                    expr.append(getter);
                }
                expr.append(')');
                return new RowExpr(expr.toString(), init.toString());
            }
            StringBuilder expr = new StringBuilder();
            expr.append("new ").append(te.getQualifiedName()).append('(');
            for (int i = 0; i < comps.size(); i++) {
                if (i > 0) expr.append(", ");
                RecordComponentElement rc = comps.get(i);
                String colName = toSnakeCase(rc.getSimpleName().toString());
                String getter = scalarGetter(rc.asType(), javaLiteral(colName));
                if (getter == null) {
                    error(method, "Unsupported record component JDBC type: " + rc.asType() + " on " + te.getQualifiedName());
                    return null;
                }
                expr.append(getter);
            }
            expr.append(')');
            return new RowExpr(expr.toString(), null);
        }
        error(method, "Unsupported @Query return element type (use a Java record or scalar): " + type);
        return null;
    }

    private static int[] resolveComponentOrdinals(
            List<? extends RecordComponentElement> comps,
            Map<String, Integer> projection) {
        if (projection == null || projection.isEmpty()) return null;
        int[] ordinals = new int[comps.size()];
        for (int i = 0; i < comps.size(); i++) {
            String compName = comps.get(i).getSimpleName().toString();
            Integer ord = projection.get(toSnakeCase(compName));
            if (ord == null) {
                ord = projection.get(compName.toLowerCase(Locale.ROOT));
            }
            if (ord == null) {
                return null;
            }
            ordinals[i] = ord;
        }
        return ordinals;
    }

    static Map<String, Integer> parseSelectProjection(String sql) {
        if (sql == null) return null;
        String trimmed = sql.trim();
        int n = trimmed.length();
        if (n < 7 || !trimmed.regionMatches(true, 0, "SELECT", 0, 6)
                || !Character.isWhitespace(trimmed.charAt(6))) {
            return null;
        }
        int pos = skipWhitespace(trimmed, 6);
        if (trimmed.regionMatches(true, pos, "DISTINCT", 0, 8)
                && pos + 8 < n && Character.isWhitespace(trimmed.charAt(pos + 8))) {
            pos = skipWhitespace(trimmed, pos + 8);
        }
        int fromIdx = findTopLevelKeyword(trimmed, pos, "FROM");
        if (fromIdx < 0) return null;
        String selectList = trimmed.substring(pos, fromIdx);
        List<String> items = splitTopLevelCommas(selectList);
        if (items.isEmpty()) return null;

        Map<String, Integer> map = new LinkedHashMap<>();
        for (int i = 0; i < items.size(); i++) {
            String item = items.get(i).trim();
            if (item.isEmpty() || item.equals("*") || item.endsWith(".*")) {
                return null;
            }
            String label = extractProjectionLabel(item);
            if (label == null || label.isEmpty()) {
                return null;
            }
            String key = label.toLowerCase(Locale.ROOT);
            if (map.containsKey(key)) {
                return null;
            }
            map.put(key, i + 1);
        }
        return map;
    }

    private static int skipWhitespace(String s, int i) {
        while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
        return i;
    }

    private static int findTopLevelKeyword(String s, int start, String keyword) {
        int n = s.length();
        int kLen = keyword.length();
        int depth = 0;
        boolean inQuote = false;
        for (int i = start; i <= n - kLen; i++) {
            char c = s.charAt(i);
            if (c == '\'') {
                inQuote = !inQuote;
            } else if (!inQuote) {
                if (c == '(') depth++;
                else if (c == ')') depth = Math.max(0, depth - 1);
                else if (depth == 0 && s.regionMatches(true, i, keyword, 0, kLen)) {
                    boolean leftOk = (i == 0) || !isIdentChar(s.charAt(i - 1));
                    boolean rightOk = (i + kLen == n) || !isIdentChar(s.charAt(i + kLen));
                    if (leftOk && rightOk) return i;
                }
            }
        }
        return -1;
    }

    private static List<String> splitTopLevelCommas(String s) {
        List<String> parts = new ArrayList<>();
        int depth = 0;
        boolean inQuote = false;
        int start = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\'') {
                inQuote = !inQuote;
            } else if (!inQuote) {
                if (c == '(') depth++;
                else if (c == ')') depth = Math.max(0, depth - 1);
                else if (c == ',' && depth == 0) {
                    parts.add(s.substring(start, i));
                    start = i + 1;
                }
            }
        }
        parts.add(s.substring(start));
        return parts;
    }

    private static String extractProjectionLabel(String item) {
        int asIdx = findLastTopLevelKeyword(item, "AS");
        if (asIdx >= 0) {
            String alias = unquoteIdentifier(item.substring(asIdx + 2).trim());
            return isValidSqlIdentifier(alias) ? alias : null;
        }
        int depth = 0;
        boolean inQuote = false;
        int lastTopWs = -1;
        for (int i = 0; i < item.length(); i++) {
            char c = item.charAt(i);
            if (c == '\'') inQuote = !inQuote;
            else if (!inQuote) {
                if (c == '(') depth++;
                else if (c == ')') depth = Math.max(0, depth - 1);
                else if (depth == 0 && Character.isWhitespace(c)) lastTopWs = i;
            }
        }
        if (lastTopWs >= 0) {
            String trailing = unquoteIdentifier(item.substring(lastTopWs + 1).trim());
            if (isValidSqlIdentifier(trailing)) return trailing;
            return null;
        }
        String base = item;
        int castIdx = base.indexOf("::");
        if (castIdx >= 0) base = base.substring(0, castIdx).trim();
        int dotIdx = base.lastIndexOf('.');
        if (dotIdx >= 0) base = base.substring(dotIdx + 1).trim();
        base = unquoteIdentifier(base);
        return isValidSqlIdentifier(base) ? base : null;
    }

    private static int findLastTopLevelKeyword(String s, String keyword) {
        int found = -1;
        int pos = 0;
        while (pos < s.length()) {
            int idx = findTopLevelKeyword(s, pos, keyword);
            if (idx < 0) break;
            found = idx;
            pos = idx + keyword.length();
        }
        return found;
    }

    private static String unquoteIdentifier(String s) {
        if (s.length() >= 2) {
            char first = s.charAt(0);
            char last = s.charAt(s.length() - 1);
            if ((first == '"' && last == '"') || (first == '`' && last == '`')) {
                return s.substring(1, s.length() - 1);
            }
        }
        return s;
    }

    private static boolean isIdentChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }

    private static boolean isValidSqlIdentifier(String s) {
        if (s == null || s.isEmpty()) return false;
        char first = s.charAt(0);
        if (!Character.isLetter(first) && first != '_') return false;
        for (int i = 1; i < s.length(); i++) {
            if (!isIdentChar(s.charAt(i))) return false;
        }
        return true;
    }

    private static String scalarGetter(TypeMirror type, String colArg) {
        return switch (type.toString()) {
            case "long" -> "_rs.getLong(" + colArg + ")";
            case "java.lang.Long" -> "_getLong(_rs, " + colArg + ")";
            case "int" -> "_rs.getInt(" + colArg + ")";
            case "java.lang.Integer" -> "_getInt(_rs, " + colArg + ")";
            case "boolean" -> "_rs.getBoolean(" + colArg + ")";
            case "java.lang.Boolean" -> "_getBoolean(_rs, " + colArg + ")";
            case "double" -> "_rs.getDouble(" + colArg + ")";
            case "java.lang.Double" -> "_getDouble(_rs, " + colArg + ")";
            case "java.lang.String" -> "_rs.getString(" + colArg + ")";
            case "java.math.BigDecimal" -> "_rs.getBigDecimal(" + colArg + ")";
            case "byte[]" -> "_rs.getBytes(" + colArg + ")";
            case "java.time.Instant" -> "_getInstant(_rs, " + colArg + ")";
            case "java.time.LocalDate" -> "_getLocalDate(_rs, " + colArg + ")";
            case "java.time.LocalDateTime" -> "_getLocalDateTime(_rs, " + colArg + ")";
            default -> null;
        };
    }

    private static String boxTypeName(TypeMirror type) {
        return switch (type.getKind()) {
            case LONG -> "Long";
            case INT -> "Integer";
            case DOUBLE -> "Double";
            case BOOLEAN -> "Boolean";
            default -> type.toString();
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

    private static void emitResultSetHelpers(StringBuilder sb) {
        sb.append("    private static Long _getLong(ResultSet rs, int c) throws SQLException { long v = rs.getLong(c); return rs.wasNull() ? null : Long.valueOf(v); }\n");
        sb.append("    private static Long _getLong(ResultSet rs, String c) throws SQLException { long v = rs.getLong(c); return rs.wasNull() ? null : Long.valueOf(v); }\n");
        sb.append("    private static Integer _getInt(ResultSet rs, int c) throws SQLException { int v = rs.getInt(c); return rs.wasNull() ? null : Integer.valueOf(v); }\n");
        sb.append("    private static Integer _getInt(ResultSet rs, String c) throws SQLException { int v = rs.getInt(c); return rs.wasNull() ? null : Integer.valueOf(v); }\n");
        sb.append("    private static Double _getDouble(ResultSet rs, int c) throws SQLException { double v = rs.getDouble(c); return rs.wasNull() ? null : Double.valueOf(v); }\n");
        sb.append("    private static Double _getDouble(ResultSet rs, String c) throws SQLException { double v = rs.getDouble(c); return rs.wasNull() ? null : Double.valueOf(v); }\n");
        sb.append("    private static Boolean _getBoolean(ResultSet rs, int c) throws SQLException { boolean v = rs.getBoolean(c); return rs.wasNull() ? null : Boolean.valueOf(v); }\n");
        sb.append("    private static Boolean _getBoolean(ResultSet rs, String c) throws SQLException { boolean v = rs.getBoolean(c); return rs.wasNull() ? null : Boolean.valueOf(v); }\n");
        sb.append("    private static java.time.Instant _getInstant(ResultSet rs, int c) throws SQLException { java.sql.Timestamp ts = rs.getTimestamp(c); return ts == null ? null : ts.toInstant(); }\n");
        sb.append("    private static java.time.Instant _getInstant(ResultSet rs, String c) throws SQLException { java.sql.Timestamp ts = rs.getTimestamp(c); return ts == null ? null : ts.toInstant(); }\n");
        sb.append("    private static java.time.LocalDate _getLocalDate(ResultSet rs, int c) throws SQLException { java.sql.Date d = rs.getDate(c); return d == null ? null : d.toLocalDate(); }\n");
        sb.append("    private static java.time.LocalDate _getLocalDate(ResultSet rs, String c) throws SQLException { java.sql.Date d = rs.getDate(c); return d == null ? null : d.toLocalDate(); }\n");
        sb.append("    private static java.time.LocalDateTime _getLocalDateTime(ResultSet rs, int c) throws SQLException { java.sql.Timestamp ts = rs.getTimestamp(c); return ts == null ? null : ts.toLocalDateTime(); }\n");
        sb.append("    private static java.time.LocalDateTime _getLocalDateTime(ResultSet rs, String c) throws SQLException { java.sql.Timestamp ts = rs.getTimestamp(c); return ts == null ? null : ts.toLocalDateTime(); }\n");
    }

    private static void appendBindStatement(StringBuilder b, String psVar, int pos, String valueExpr, String typeName) {
        switch (typeName) {
            case "long" -> b.append(psVar).append(".setLong(").append(pos).append(", ").append(valueExpr).append(");");
            case "int" -> b.append(psVar).append(".setInt(").append(pos).append(", ").append(valueExpr).append(");");
            case "boolean" -> b.append(psVar).append(".setBoolean(").append(pos).append(", ").append(valueExpr).append(");");
            case "double" -> b.append(psVar).append(".setDouble(").append(pos).append(", ").append(valueExpr).append(");");
            case "java.lang.String" -> b.append(psVar).append(".setString(").append(pos).append(", ").append(valueExpr).append(");");
            case "java.math.BigDecimal" -> b.append(psVar).append(".setBigDecimal(").append(pos).append(", ").append(valueExpr).append(");");
            case "byte[]" -> b.append(psVar).append(".setBytes(").append(pos).append(", ").append(valueExpr).append(");");
            case "java.time.Instant" -> b.append(psVar).append(".setTimestamp(").append(pos).append(", ").append(valueExpr).append(" == null ? null : java.sql.Timestamp.from(").append(valueExpr).append("));");
            default -> b.append(psVar).append(".setObject(").append(pos).append(", ").append(valueExpr).append(");");
        }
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
        sb.append("import com.reactor.rust.jdbc.JdbcTransactions;\n\n");
        sb.append("/** Compile-time zero-proxy, zero-lambda @Transactional wrapper for ")
          .append(owner.getQualifiedName()).append(". */\n");
        sb.append("public final class ").append(genSimple).append(" extends ").append(owner.getQualifiedName()).append(" {\n");
        sb.append("    private final JdbcTransactions _reactorTransactions;\n\n");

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
        int optsIdx = 0;
        for (ExecutableElement m : methods) {
            String sigKey = m.getSimpleName() + ":" + m.getParameters().size();
            if (!emittedSigs.add(sigKey)) continue;
            Transactional tx = m.getAnnotation(Transactional.class);
            if (tx == null) tx = classTx;
            int isolation = tx.isolation() == 0 ? java.sql.Connection.TRANSACTION_READ_COMMITTED : tx.isolation();
            String optsConst = "_OPTS_" + (optsIdx++);
            sb.append("    private static final JdbcTransactions.Options ").append(optsConst)
              .append(" = new JdbcTransactions.Options(")
              .append(tx.readOnly()).append(", ").append(isolation).append(", ").append(tx.timeoutSeconds()).append(");\n");

            sb.append("    @Override\n    public ").append(m.getReturnType()).append(' ').append(m.getSimpleName()).append('(');
            List<? extends VariableElement> mParams = m.getParameters();
            for (int i = 0; i < mParams.size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append(mParams.get(i).asType()).append(' ').append(mParams.get(i).getSimpleName());
            }
            sb.append(") {\n");

            StringBuilder call = new StringBuilder("super.").append(m.getSimpleName()).append('(');
            for (int i = 0; i < mParams.size(); i++) {
                if (i > 0) call.append(", ");
                call.append(mParams.get(i).getSimpleName());
            }
            call.append(')');

            sb.append("        JdbcTransactionScope.TxHandle _tx = JdbcTransactionScope.enter(_reactorTransactions, ")
              .append(optsConst).append(");\n");
            sb.append("        try {\n");
            if (m.getReturnType().getKind() == TypeKind.VOID) {
                sb.append("            ").append(call).append(";\n");
                sb.append("            _tx.commit();\n");
            } else {
                sb.append("            ").append(m.getReturnType()).append(" _res = ").append(call).append(";\n");
                sb.append("            _tx.commit();\n");
                sb.append("            return _res;\n");
            }
            sb.append("        } catch (Throwable _err) {\n");
            sb.append("            throw _tx.fail(_err);\n");
            sb.append("        } finally {\n");
            sb.append("            _tx.close();\n");
            sb.append("        }\n");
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
