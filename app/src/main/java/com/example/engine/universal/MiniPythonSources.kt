package com.example.engine.universal

/**
 * Generates a real, self-contained pure-Java Python subset interpreter (`MiniPythonEngine.java`)
 * compiled directly inside generated Python APKs (100% offline, zero native .so bloat).
 *
 * Supports variables, numbers, strings, f-strings, lists, dicts, tuples, slicing, arithmetic,
 * comparisons, boolean ops, if/elif/else, for/while/range/enumerate, break/continue, def with
 * recursion and default args, try/except, math module, local .py imports, print(), and input().
 * Honestly reports unsupported external C/PyPI packages (e.g. numpy, flask, torch).
 */
object MiniPythonSources {

    fun miniPythonEngineJava(pkg: String): String = """package $pkg;

import java.util.*;

public class MiniPythonEngine {
    public interface IO {
        void print(String text);
        String input(String prompt);
        String loadModule(String moduleName);
    }

    private static class ReturnSignal extends RuntimeException {
        final Object value;
        ReturnSignal(Object v) { this.value = v; }
    }
    private static class BreakSignal extends RuntimeException {}
    private static class ContinueSignal extends RuntimeException {}

    private static class PyFunc {
        final String name;
        final List<String> params;
        final Map<String, String> defaults;
        final List<Stmt> body;
        final Map<String, Object> closure;
        PyFunc(String n, List<String> p, Map<String, String> d, List<Stmt> b, Map<String, Object> c) {
            name = n; params = p; defaults = d; body = b; closure = c;
        }
    }

    private static class Stmt {
        final String kind; // LINE, IF, FOR, WHILE, DEF, TRY
        final String header;
        final List<Stmt> body = new ArrayList<Stmt>();
        final List<String> elifConds = new ArrayList<String>();
        final List<List<Stmt>> elifBodies = new ArrayList<List<Stmt>>();
        final List<Stmt> elseBody = new ArrayList<Stmt>();
        Stmt(String k, String h) { kind = k; header = h; }
    }

    private final IO io;
    private final Map<String, Object> globals = new LinkedHashMap<String, Object>();
    private final Set<String> loadedModules = new HashSet<String>();
    private int steps = 0;
    private static final int MAX_STEPS = 400000;

    public MiniPythonEngine(IO io) {
        this.io = io;
        globals.put("True", Boolean.TRUE);
        globals.put("False", Boolean.FALSE);
        globals.put("None", null);
    }

    public void exec(String source) {
        List<Stmt> stmts = parseBlock(preprocessLines(source), new int[]{0}, 0);
        execBlock(stmts, globals);
    }

    private List<String[]> preprocessLines(String src) {
        List<String[]> out = new ArrayList<String[]>();
        String[] raw = src.replace("\r\n", "\n").replace("\r", "\n").split("\n", -1);
        for (String line : raw) {
            String noComment = stripInlineComment(line);
            if (noComment.trim().isEmpty()) continue;
            int indent = 0;
            for (int i = 0; i < noComment.length(); i++) {
                char c = noComment.charAt(i);
                if (c == ' ') indent++;
                else if (c == '\t') indent += 4;
                else break;
            }
            out.add(new String[]{ String.valueOf(indent), noComment.trim() });
        }
        return out;
    }

    private String stripInlineComment(String line) {
        boolean inS = false, inD = false, esc = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (esc) { esc = false; continue; }
            if (c == '\\' && (inS || inD)) { esc = true; continue; }
            if (c == '\'' && !inD) inS = !inS;
            else if (c == '"' && !inS) inD = !inD;
            else if (c == '#' && !inS && !inD) return line.substring(0, i);
        }
        return line;
    }

    private List<Stmt> parseBlock(List<String[]> lines, int[] idx, int minIndent) {
        List<Stmt> block = new ArrayList<Stmt>();
        while (idx[0] < lines.size()) {
            int indent = Integer.parseInt(lines.get(idx[0])[0]);
            if (indent < minIndent) break;
            String text = lines.get(idx[0])[1];
            idx[0]++;

            if (text.startsWith("if ") && text.endsWith(":")) {
                Stmt s = new Stmt("IF", text.substring(3, text.length() - 1).trim());
                if (idx[0] < lines.size() && Integer.parseInt(lines.get(idx[0])[0]) > indent) {
                    s.body.addAll(parseBlock(lines, idx, Integer.parseInt(lines.get(idx[0])[0])));
                }
                while (idx[0] < lines.size() && Integer.parseInt(lines.get(idx[0])[0]) == indent) {
                    String next = lines.get(idx[0])[1];
                    if (next.startsWith("elif ") && next.endsWith(":")) {
                        idx[0]++;
                        s.elifConds.add(next.substring(5, next.length() - 1).trim());
                        List<Stmt> eb = new ArrayList<Stmt>();
                        if (idx[0] < lines.size() && Integer.parseInt(lines.get(idx[0])[0]) > indent) {
                            eb.addAll(parseBlock(lines, idx, Integer.parseInt(lines.get(idx[0])[0])));
                        }
                        s.elifBodies.add(eb);
                    } else if (next.equals("else:")) {
                        idx[0]++;
                        if (idx[0] < lines.size() && Integer.parseInt(lines.get(idx[0])[0]) > indent) {
                            s.elseBody.addAll(parseBlock(lines, idx, Integer.parseInt(lines.get(idx[0])[0])));
                        }
                        break;
                    } else break;
                }
                block.add(s);
            } else if (text.startsWith("for ") && text.endsWith(":")) {
                Stmt s = new Stmt("FOR", text.substring(4, text.length() - 1).trim());
                if (idx[0] < lines.size() && Integer.parseInt(lines.get(idx[0])[0]) > indent) {
                    s.body.addAll(parseBlock(lines, idx, Integer.parseInt(lines.get(idx[0])[0])));
                }
                block.add(s);
            } else if (text.startsWith("while ") && text.endsWith(":")) {
                Stmt s = new Stmt("WHILE", text.substring(6, text.length() - 1).trim());
                if (idx[0] < lines.size() && Integer.parseInt(lines.get(idx[0])[0]) > indent) {
                    s.body.addAll(parseBlock(lines, idx, Integer.parseInt(lines.get(idx[0])[0])));
                }
                block.add(s);
            } else if (text.startsWith("def ") && text.endsWith(":")) {
                Stmt s = new Stmt("DEF", text.substring(4, text.length() - 1).trim());
                if (idx[0] < lines.size() && Integer.parseInt(lines.get(idx[0])[0]) > indent) {
                    s.body.addAll(parseBlock(lines, idx, Integer.parseInt(lines.get(idx[0])[0])));
                }
                block.add(s);
            } else if (text.equals("try:")) {
                Stmt s = new Stmt("TRY", "");
                if (idx[0] < lines.size() && Integer.parseInt(lines.get(idx[0])[0]) > indent) {
                    s.body.addAll(parseBlock(lines, idx, Integer.parseInt(lines.get(idx[0])[0])));
                }
                while (idx[0] < lines.size() && Integer.parseInt(lines.get(idx[0])[0]) == indent) {
                    String next = lines.get(idx[0])[1];
                    if (next.startsWith("except") && next.endsWith(":")) {
                        idx[0]++;
                        if (idx[0] < lines.size() && Integer.parseInt(lines.get(idx[0])[0]) > indent) {
                            s.elseBody.addAll(parseBlock(lines, idx, Integer.parseInt(lines.get(idx[0])[0])));
                        }
                    } else break;
                }
                block.add(s);
            } else {
                block.add(new Stmt("LINE", text));
            }
        }
        return block;
    }

    private void tick() {
        if (++steps > MAX_STEPS) {
            throw new RuntimeException("Execution stopped: step limit (" + MAX_STEPS + ") exceeded.");
        }
    }

    private void execBlock(List<Stmt> stmts, Map<String, Object> env) {
        for (Stmt s : stmts) {
            tick();
            if ("IF".equals(s.kind)) {
                if (toBool(eval(s.header, env))) {
                    execBlock(s.body, env);
                } else {
                    boolean matched = false;
                    for (int i = 0; i < s.elifConds.size(); i++) {
                        if (toBool(eval(s.elifConds.get(i), env))) {
                            execBlock(s.elifBodies.get(i), env);
                            matched = true;
                            break;
                        }
                    }
                    if (!matched) execBlock(s.elseBody, env);
                }
            } else if ("FOR".equals(s.kind)) {
                int inIdx = findTopLevelKeyword(s.header, " in ");
                if (inIdx < 0) throw new RuntimeException("SyntaxError: invalid for loop: " + s.header);
                String target = s.header.substring(0, inIdx).trim();
                Object iterable = eval(s.header.substring(inIdx + 4).trim(), env);
                List<Object> items = toIterableList(iterable);
                for (Object item : items) {
                    tick();
                    assignTarget(target, item, env);
                    try {
                        execBlock(s.body, env);
                    } catch (BreakSignal b) { break; }
                      catch (ContinueSignal c) { continue; }
                }
            } else if ("WHILE".equals(s.kind)) {
                while (toBool(eval(s.header, env))) {
                    tick();
                    try {
                        execBlock(s.body, env);
                    } catch (BreakSignal b) { break; }
                      catch (ContinueSignal c) { continue; }
                }
            } else if ("DEF".equals(s.kind)) {
                int open = s.header.indexOf('(');
                int close = s.header.lastIndexOf(')');
                String fnName = s.header.substring(0, open).trim();
                String paramStr = s.header.substring(open + 1, close).trim();
                List<String> params = new ArrayList<String>();
                Map<String, String> defaults = new HashMap<String, String>();
                if (!paramStr.isEmpty()) {
                    for (String p : splitTopLevel(paramStr, ',')) {
                        String pt = p.trim();
                        int eq = pt.indexOf('=');
                        if (eq >= 0) {
                            String pn = pt.substring(0, eq).trim();
                            params.add(pn);
                            defaults.put(pn, pt.substring(eq + 1).trim());
                        } else {
                            params.add(pt);
                        }
                    }
                }
                env.put(fnName, new PyFunc(fnName, params, defaults, s.body, env));
            } else if ("TRY".equals(s.kind)) {
                try {
                    execBlock(s.body, env);
                } catch (ReturnSignal rs) { throw rs; }
                  catch (BreakSignal bs) { throw bs; }
                  catch (ContinueSignal cs) { throw cs; }
                  catch (RuntimeException ex) {
                    execBlock(s.elseBody, env);
                }
            } else {
                execLine(s.header, env);
            }
        }
    }

    private void execLine(String line, Map<String, Object> env) {
        if (line.equals("pass")) return;
        if (line.equals("break")) throw new BreakSignal();
        if (line.equals("continue")) throw new ContinueSignal();
        if (line.equals("return")) throw new ReturnSignal(null);
        if (line.startsWith("return ")) throw new ReturnSignal(eval(line.substring(7).trim(), env));
        if (line.startsWith("import ")) {
            String mod = line.substring(7).trim().split("\\s+")[0];
            handleImport(mod);
            return;
        }
        if (line.startsWith("from ") && line.contains(" import ")) {
            String mod = line.substring(5, line.indexOf(" import ")).trim();
            handleImport(mod);
            return;
        }

        // Augmented assignment (+=, -=, *=, /=)
        String[] augOps = { "+=", "-=", "*=", "/=", "%=" };
        for (String op : augOps) {
            int pos = findTopLevelOp(line, op);
            if (pos > 0) {
                String lhs = line.substring(0, pos).trim();
                Object rhs = eval(line.substring(pos + op.length()).trim(), env);
                Object cur = eval(lhs, env);
                Object next = applyBinary(op.substring(0, 1), cur, rhs);
                assignTarget(lhs, next, env);
                return;
            }
        }

        // Simple assignment (=)
        int eq = findAssignmentEquals(line);
        if (eq > 0) {
            String lhs = line.substring(0, eq).trim();
            Object rhs = eval(line.substring(eq + 1).trim(), env);
            assignTarget(lhs, rhs, env);
            return;
        }

        eval(line, env);
    }

    private void handleImport(String mod) {
        if ("math".equals(mod)) {
            Map<String, Object> mathMod = new HashMap<String, Object>();
            mathMod.put("pi", Math.PI);
            mathMod.put("e", Math.E);
            mathMod.put("__builtin_math__", Boolean.TRUE);
            globals.put("math", mathMod);
            return;
        }
        if (loadedModules.contains(mod)) return;
        String src = io.loadModule(mod);
        if (src != null) {
            loadedModules.add(mod);
            exec(src);
            return;
        }
        throw new RuntimeException(
            "ModuleNotFoundError: '" + mod + "' is not bundled in the offline pure-Java MiniPython engine. " +
            "Only pure-Python local modules and 'math' are supported offline (external packages like numpy/flask/torch require CPython)."
        );
    }

    @SuppressWarnings("unchecked")
    private void assignTarget(String target, Object val, Map<String, Object> env) {
        if (target.contains(",") && !target.contains("[")) {
            List<String> parts = splitTopLevel(target, ',');
            List<Object> vals = toIterableList(val);
            for (int i = 0; i < parts.size(); i++) {
                assignTarget(parts.get(i).trim(), i < vals.size() ? vals.get(i) : null, env);
            }
            return;
        }
        if (target.endsWith("]") && target.contains("[")) {
            int br = target.indexOf('[');
            Object container = eval(target.substring(0, br).trim(), env);
            Object key = eval(target.substring(br + 1, target.length() - 1).trim(), env);
            if (container instanceof List) {
                List<Object> l = (List<Object>) container;
                int idx = toInt(key);
                if (idx < 0) idx += l.size();
                l.set(idx, val);
                return;
            }
            if (container instanceof Map) {
                ((Map<Object, Object>) container).put(key, val);
                return;
            }
        }
        env.put(target, val);
    }

    private Object eval(String exprRaw, Map<String, Object> env) {
        String expr = exprRaw.trim();
        if (expr.isEmpty()) return null;

        // Strip outer matching parentheses if whole expression is wrapped
        while (isWrappedInParens(expr)) {
            expr = expr.substring(1, expr.length() - 1).trim();
        }

        // Boolean ops: or, and, not
        int orIdx = findTopLevelKeyword(expr, " or ");
        if (orIdx > 0) {
            Object l = eval(expr.substring(0, orIdx), env);
            return toBool(l) ? l : eval(expr.substring(orIdx + 4), env);
        }
        int andIdx = findTopLevelKeyword(expr, " and ");
        if (andIdx > 0) {
            Object l = eval(expr.substring(0, andIdx), env);
            return !toBool(l) ? l : eval(expr.substring(andIdx + 5), env);
        }
        if (expr.startsWith("not ")) return !toBool(eval(expr.substring(4), env));

        // Comparisons
        String[] cmpOps = { "==", "!=", "<=", ">=", " not in ", " in ", "<", ">" };
        for (String op : cmpOps) {
            int pos = op.contains(" ") ? findTopLevelKeyword(expr, op) : findTopLevelOp(expr, op);
            if (pos > 0) {
                Object l = eval(expr.substring(0, pos), env);
                Object r = eval(expr.substring(pos + op.length()), env);
                return compareOp(op.trim(), l, r);
            }
        }

        // + / - (left-associative, scan from right)
        int addPos = findLastTopLevelAddSub(expr);
        if (addPos > 0) {
            String op = expr.substring(addPos, addPos + 1);
            return applyBinary(op, eval(expr.substring(0, addPos), env), eval(expr.substring(addPos + 1), env));
        }

        // *, /, //, %
        int mulPos = findLastTopLevelMulDiv(expr);
        if (mulPos > 0) {
            String op = (mulPos + 1 < expr.length() && expr.charAt(mulPos) == '/' && expr.charAt(mulPos + 1) == '/')
                ? "//" : expr.substring(mulPos, mulPos + 1);
            return applyBinary(op, eval(expr.substring(0, mulPos), env), eval(expr.substring(mulPos + op.length()), env));
        }

        // ** power
        int powPos = findTopLevelOp(expr, "**");
        if (powPos > 0) {
            return Math.pow(toDouble(eval(expr.substring(0, powPos), env)), toDouble(eval(expr.substring(powPos + 2), env)));
        }

        // Unary minus / plus
        if (expr.startsWith("-")) {
            Object v = eval(expr.substring(1), env);
            return (v instanceof Long) ? -((Long) v) : -toDouble(v);
        }
        if (expr.startsWith("+")) return eval(expr.substring(1), env);

        // Literals
        if (expr.equals("True")) return Boolean.TRUE;
        if (expr.equals("False")) return Boolean.FALSE;
        if (expr.equals("None")) return null;

        // f-string
        if ((expr.startsWith("f\"") && expr.endsWith("\"")) || (expr.startsWith("f'") && expr.endsWith("'"))) {
            String inner = unescapeString(expr.substring(2, expr.length() - 1));
            return evalFString(inner, env);
        }

        // Plain string literal
        if ((expr.startsWith("\"") && expr.endsWith("\"") && isSingleStringLiteral(expr, '"')) ||
            (expr.startsWith("'") && expr.endsWith("'") && isSingleStringLiteral(expr, '\''))) {
            return unescapeString(expr.substring(1, expr.length() - 1));
        }

        // List literal
        if (expr.startsWith("[") && expr.endsWith("]") && matchingBracket(expr, 0, '[', ']') == expr.length() - 1) {
            String inner = expr.substring(1, expr.length() - 1).trim();
            List<Object> list = new ArrayList<Object>();
            if (!inner.isEmpty()) {
                for (String item : splitTopLevel(inner, ',')) {
                    if (!item.trim().isEmpty()) list.add(eval(item, env));
                }
            }
            return list;
        }

        // Dict literal
        if (expr.startsWith("{") && expr.endsWith("}") && matchingBracket(expr, 0, '{', '}') == expr.length() - 1) {
            String inner = expr.substring(1, expr.length() - 1).trim();
            Map<Object, Object> map = new LinkedHashMap<Object, Object>();
            if (!inner.isEmpty()) {
                for (String pair : splitTopLevel(inner, ',')) {
                    int colon = findTopLevelOp(pair, ":");
                    if (colon > 0) {
                        map.put(eval(pair.substring(0, colon), env), eval(pair.substring(colon + 1), env));
                    }
                }
            }
            return map;
        }

        // Number
        if (expr.matches("\\d+")) return Long.parseLong(expr);
        if (expr.matches("\\d+\\.\\d+")) return Double.parseDouble(expr);

        // Indexing / slicing at end: foo[idx]
        if (expr.endsWith("]")) {
            int openBr = findMatchingOpenFromEnd(expr, '[', ']');
            if (openBr > 0) {
                Object target = eval(expr.substring(0, openBr), env);
                String sliceStr = expr.substring(openBr + 1, expr.length() - 1).trim();
                return applyIndexOrSlice(target, sliceStr, env);
            }
        }

        // Function / method call
        if (expr.endsWith(")")) {
            int openP = findMatchingOpenFromEnd(expr, '(', ')');
            if (openP > 0) {
                String callee = expr.substring(0, openP).trim();
                String argStr = expr.substring(openP + 1, expr.length() - 1).trim();
                List<Object> args = new ArrayList<Object>();
                if (!argStr.isEmpty()) {
                    for (String a : splitTopLevel(argStr, ',')) args.add(eval(a, env));
                }
                int dot = findLastTopLevelDot(callee);
                if (dot > 0) {
                    Object obj = eval(callee.substring(0, dot), env);
                    String meth = callee.substring(dot + 1).trim();
                    return callMethod(obj, meth, args);
                }
                return callFunction(callee, args, env);
            }
        }

        // Attribute access (e.g. math.pi)
        int dot = findLastTopLevelDot(expr);
        if (dot > 0) {
            Object obj = eval(expr.substring(0, dot), env);
            String attr = expr.substring(dot + 1).trim();
            if (obj instanceof Map) return ((Map<?, ?>) obj).get(attr);
        }

        // Variable lookup
        if (env.containsKey(expr)) return env.get(expr);
        if (globals.containsKey(expr)) return globals.get(expr);
        throw new RuntimeException("NameError: name '" + expr + "' is not defined");
    }

    private String evalFString(String inner, Map<String, Object> env) {
        StringBuilder sb = new StringBuilder();
        int i = 0;
        while (i < inner.length()) {
            char c = inner.charAt(i);
            if (c == '{') {
                int end = inner.indexOf('}', i + 1);
                if (end > i) {
                    String sub = inner.substring(i + 1, end).trim();
                    sb.append(pyStr(eval(sub, env)));
                    i = end + 1;
                    continue;
                }
            }
            sb.append(c);
            i++;
        }
        return sb.toString();
    }

    private Object callFunction(String name, List<Object> args, Map<String, Object> env) {
        if ("print".equals(name)) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < args.size(); i++) {
                if (i > 0) sb.append(' ');
                sb.append(pyStr(args.get(i)));
            }
            io.print(sb.toString());
            return null;
        }
        if ("input".equals(name)) {
            String prompt = args.isEmpty() ? "" : pyStr(args.get(0));
            return io.input(prompt);
        }
        if ("len".equals(name)) {
            Object o = args.get(0);
            if (o instanceof String) return (long) ((String) o).length();
            if (o instanceof List) return (long) ((List<?>) o).size();
            if (o instanceof Map) return (long) ((Map<?, ?>) o).size();
            return 0L;
        }
        if ("str".equals(name)) return args.isEmpty() ? "" : pyStr(args.get(0));
        if ("int".equals(name)) return args.isEmpty() ? 0L : (long) toInt(args.get(0));
        if ("float".equals(name)) return args.isEmpty() ? 0.0 : toDouble(args.get(0));
        if ("bool".equals(name)) return !args.isEmpty() && toBool(args.get(0));
        if ("abs".equals(name)) {
            Object o = args.get(0);
            return (o instanceof Long) ? Math.abs((Long) o) : Math.abs(toDouble(o));
        }
        if ("round".equals(name)) {
            double v = toDouble(args.get(0));
            return args.size() > 1 ? Math.round(v * Math.pow(10, toInt(args.get(1)))) / Math.pow(10, toInt(args.get(1))) : Math.round(v);
        }
        if ("range".equals(name)) {
            int start = args.size() >= 2 ? toInt(args.get(0)) : 0;
            int stop = args.size() == 1 ? toInt(args.get(0)) : toInt(args.get(1));
            int step = args.size() >= 3 ? toInt(args.get(2)) : 1;
            List<Object> r = new ArrayList<Object>();
            if (step > 0) for (int i = start; i < stop; i += step) r.add((long) i);
            else if (step < 0) for (int i = start; i > stop; i += step) r.add((long) i);
            return r;
        }
        if ("sum".equals(name)) {
            double s = 0.0;
            boolean isFloat = false;
            for (Object o : toIterableList(args.get(0))) {
                if (o instanceof Double) isFloat = true;
                s += toDouble(o);
            }
            return isFloat ? (Object) s : (Object) (long) s;
        }
        if ("min".equals(name)) {
            List<Object> vals = args.size() == 1 ? toIterableList(args.get(0)) : args;
            Object best = vals.get(0);
            for (Object v : vals) if (toDouble(v) < toDouble(best)) best = v;
            return best;
        }
        if ("max".equals(name)) {
            List<Object> vals = args.size() == 1 ? toIterableList(args.get(0)) : args;
            Object best = vals.get(0);
            for (Object v : vals) if (toDouble(v) > toDouble(best)) best = v;
            return best;
        }
        if ("sorted".equals(name)) {
            List<Object> copy = new ArrayList<Object>(toIterableList(args.get(0)));
            Collections.sort(copy, new Comparator<Object>() {
                @Override public int compare(Object a, Object b) {
                    if (a instanceof Number && b instanceof Number) return Double.compare(toDouble(a), toDouble(b));
                    return pyStr(a).compareTo(pyStr(b));
                }
            });
            return copy;
        }
        if ("list".equals(name)) return args.isEmpty() ? new ArrayList<Object>() : new ArrayList<Object>(toIterableList(args.get(0)));
        if ("dict".equals(name)) return new LinkedHashMap<Object, Object>();
        if ("enumerate".equals(name)) {
            List<Object> src = toIterableList(args.get(0));
            List<Object> res = new ArrayList<Object>();
            for (int i = 0; i < src.size(); i++) {
                List<Object> pair = new ArrayList<Object>();
                pair.add((long) i); pair.add(src.get(i));
                res.add(pair);
            }
            return res;
        }
        if ("chr".equals(name)) return String.valueOf((char) toInt(args.get(0)));
        if ("ord".equals(name)) return (long) pyStr(args.get(0)).charAt(0);
        if ("type".equals(name)) {
            Object o = args.get(0);
            if (o == null) return "<class 'NoneType'>";
            if (o instanceof Boolean) return "<class 'bool'>";
            if (o instanceof Long) return "<class 'int'>";
            if (o instanceof Double) return "<class 'float'>";
            if (o instanceof String) return "<class 'str'>";
            if (o instanceof List) return "<class 'list'>";
            if (o instanceof Map) return "<class 'dict'>";
            return "<class 'object'>";
        }

        Object fnObj = env.containsKey(name) ? env.get(name) : globals.get(name);
        if (fnObj instanceof PyFunc) {
            PyFunc fn = (PyFunc) fnObj;
            Map<String, Object> local = new LinkedHashMap<String, Object>();
            for (int i = 0; i < fn.params.size(); i++) {
                String pn = fn.params.get(i);
                if (i < args.size()) local.put(pn, args.get(i));
                else if (fn.defaults.containsKey(pn)) local.put(pn, eval(fn.defaults.get(pn), fn.closure));
                else local.put(pn, null);
            }
            try {
                execBlock(fn.body, local);
            } catch (ReturnSignal rs) {
                return rs.value;
            }
            return null;
        }
        throw new RuntimeException("NameError: function '" + name + "' is not defined");
    }

    @SuppressWarnings("unchecked")
    private Object callMethod(Object obj, String meth, List<Object> args) {
        if (obj instanceof Map && Boolean.TRUE.equals(((Map<?, ?>) obj).get("__builtin_math__"))) {
            double x = args.isEmpty() ? 0.0 : toDouble(args.get(0));
            if ("sqrt".equals(meth)) return Math.sqrt(x);
            if ("sin".equals(meth)) return Math.sin(x);
            if ("cos".equals(meth)) return Math.cos(x);
            if ("tan".equals(meth)) return Math.tan(x);
            if ("floor".equals(meth)) return (long) Math.floor(x);
            if ("ceil".equals(meth)) return (long) Math.ceil(x);
            if ("fabs".equals(meth)) return Math.abs(x);
            if ("log".equals(meth)) return Math.log(x);
            if ("log10".equals(meth)) return Math.log10(x);
            if ("pow".equals(meth)) return Math.pow(x, toDouble(args.get(1)));
        }
        if (obj instanceof String) {
            String s = (String) obj;
            if ("upper".equals(meth)) return s.toUpperCase(Locale.US);
            if ("lower".equals(meth)) return s.toLowerCase(Locale.US);
            if ("strip".equals(meth)) return s.trim();
            if ("split".equals(meth)) {
                String sep = args.isEmpty() ? "\\s+" : java.util.regex.Pattern.quote(pyStr(args.get(0)));
                return new ArrayList<Object>(Arrays.asList(s.split(sep)));
            }
            if ("join".equals(meth)) {
                StringBuilder sb = new StringBuilder();
                List<Object> items = toIterableList(args.get(0));
                for (int i = 0; i < items.size(); i++) {
                    if (i > 0) sb.append(s);
                    sb.append(pyStr(items.get(i)));
                }
                return sb.toString();
            }
            if ("replace".equals(meth)) return s.replace(pyStr(args.get(0)), pyStr(args.get(1)));
            if ("startswith".equals(meth)) return s.startsWith(pyStr(args.get(0)));
            if ("endswith".equals(meth)) return s.endsWith(pyStr(args.get(0)));
            if ("find".equals(meth)) return (long) s.indexOf(pyStr(args.get(0)));
            if ("isdigit".equals(meth)) return !s.isEmpty() && s.matches("\\d+");
        }
        if (obj instanceof List) {
            List<Object> l = (List<Object>) obj;
            if ("append".equals(meth)) { l.add(args.get(0)); return null; }
            if ("extend".equals(meth)) { l.addAll(toIterableList(args.get(0))); return null; }
            if ("pop".equals(meth)) { return l.remove(args.isEmpty() ? l.size() - 1 : toInt(args.get(0))); }
            if ("clear".equals(meth)) { l.clear(); return null; }
            if ("reverse".equals(meth)) { Collections.reverse(l); return null; }
            if ("sort".equals(meth)) {
                Collections.sort(l, new Comparator<Object>() {
                    @Override public int compare(Object a, Object b) {
                        if (a instanceof Number && b instanceof Number) return Double.compare(toDouble(a), toDouble(b));
                        return pyStr(a).compareTo(pyStr(b));
                    }
                });
                return null;
            }
        }
        if (obj instanceof Map) {
            Map<Object, Object> m = (Map<Object, Object>) obj;
            if ("keys".equals(meth)) return new ArrayList<Object>(m.keySet());
            if ("values".equals(meth)) return new ArrayList<Object>(m.values());
            if ("get".equals(meth)) {
                Object k = args.get(0);
                return m.containsKey(k) ? m.get(k) : (args.size() > 1 ? args.get(1) : null);
            }
            if ("pop".equals(meth)) return m.remove(args.get(0));
            if ("clear".equals(meth)) { m.clear(); return null; }
        }
        throw new RuntimeException("AttributeError: unknown method '" + meth + "'");
    }

    private Object applyIndexOrSlice(Object target, String sliceStr, Map<String, Object> env) {
        if (sliceStr.contains(":")) {
            int c = findTopLevelOp(sliceStr, ":");
            String sPart = sliceStr.substring(0, c).trim();
            String ePart = sliceStr.substring(c + 1).trim();
            if (target instanceof String) {
                String s = (String) target;
                int a = sPart.isEmpty() ? 0 : toInt(eval(sPart, env));
                int b = ePart.isEmpty() ? s.length() : toInt(eval(ePart, env));
                if (a < 0) a += s.length(); if (b < 0) b += s.length();
                return s.substring(Math.max(0, a), Math.min(s.length(), b));
            }
            if (target instanceof List) {
                List<?> l = (List<?>) target;
                int a = sPart.isEmpty() ? 0 : toInt(eval(sPart, env));
                int b = ePart.isEmpty() ? l.size() : toInt(eval(ePart, env));
                if (a < 0) a += l.size(); if (b < 0) b += l.size();
                return new ArrayList<Object>(l.subList(Math.max(0, a), Math.min(l.size(), b)));
            }
        }
        Object key = eval(sliceStr, env);
        if (target instanceof List) {
            List<?> l = (List<?>) target;
            int idx = toInt(key);
            if (idx < 0) idx += l.size();
            return l.get(idx);
        }
        if (target instanceof String) {
            String s = (String) target;
            int idx = toInt(key);
            if (idx < 0) idx += s.length();
            return String.valueOf(s.charAt(idx));
        }
        if (target instanceof Map) return ((Map<?, ?>) target).get(key);
        throw new RuntimeException("TypeError: object is not subscriptable");
    }

    private Object applyBinary(String op, Object a, Object b) {
        if ("+".equals(op)) {
            if (a instanceof String || b instanceof String) return pyStr(a) + pyStr(b);
            if (a instanceof List && b instanceof List) {
                List<Object> r = new ArrayList<Object>((List<?>) a); r.addAll((List<?>) b); return r;
            }
            return (a instanceof Double || b instanceof Double) ? (Object)(toDouble(a) + toDouble(b)) : (Object)(toLong(a) + toLong(b));
        }
        if ("-".equals(op)) return (a instanceof Double || b instanceof Double) ? (Object)(toDouble(a) - toDouble(b)) : (Object)(toLong(a) - toLong(b));
        if ("*".equals(op)) {
            if (a instanceof String && b instanceof Number) {
                StringBuilder sb = new StringBuilder();
                int count = toInt(b);
                for (int i = 0; i < count; i++) sb.append(a);
                return sb.toString();
            }
            return (a instanceof Double || b instanceof Double) ? (Object)(toDouble(a) * toDouble(b)) : (Object)(toLong(a) * toLong(b));
        }
        if ("/".equals(op)) return toDouble(a) / toDouble(b);
        if ("//".equals(op)) return (long) Math.floor(toDouble(a) / toDouble(b));
        if ("%".equals(op)) return (a instanceof Double || b instanceof Double) ? (Object)(toDouble(a) % toDouble(b)) : (Object)(toLong(a) % toLong(b));
        throw new RuntimeException("Unsupported operator: " + op);
    }

    private boolean compareOp(String op, Object a, Object b) {
        if ("==".equals(op)) return Objects.equals(a, b) || (a instanceof Number && b instanceof Number && toDouble(a) == toDouble(b));
        if ("!=".equals(op)) return !compareOp("==", a, b);
        if ("in".equals(op)) {
            if (b instanceof String) return ((String) b).contains(pyStr(a));
            if (b instanceof List) return ((List<?>) b).contains(a);
            if (b instanceof Map) return ((Map<?, ?>) b).containsKey(a);
            return false;
        }
        if ("not in".equals(op)) return !compareOp("in", a, b);
        double da = toDouble(a), db = toDouble(b);
        if ("<".equals(op)) return da < db;
        if ("<=".equals(op)) return da <= db;
        if (">".equals(op)) return da > db;
        if (">=".equals(op)) return da >= db;
        return false;
    }

    private List<Object> toIterableList(Object o) {
        if (o instanceof List) {
            @SuppressWarnings("unchecked") List<Object> l = (List<Object>) o;
            return l;
        }
        if (o instanceof String) {
            List<Object> chars = new ArrayList<Object>();
            for (char c : ((String) o).toCharArray()) chars.add(String.valueOf(c));
            return chars;
        }
        if (o instanceof Map) return new ArrayList<Object>(((Map<?, ?>) o).keySet());
        return Collections.emptyList();
    }

    private boolean toBool(Object o) {
        if (o == null) return false;
        if (o instanceof Boolean) return (Boolean) o;
        if (o instanceof Long) return (Long) o != 0L;
        if (o instanceof Double) return (Double) o != 0.0;
        if (o instanceof String) return !((String) o).isEmpty();
        if (o instanceof List) return !((List<?>) o).isEmpty();
        if (o instanceof Map) return !((Map<?, ?>) o).isEmpty();
        return true;
    }

    private long toLong(Object o) {
        if (o instanceof Long) return (Long) o;
        if (o instanceof Double) return ((Double) o).longValue();
        if (o instanceof Boolean) return ((Boolean) o) ? 1L : 0L;
        return Long.parseLong(pyStr(o).trim());
    }
    private int toInt(Object o) { return (int) toLong(o); }
    private double toDouble(Object o) {
        if (o instanceof Number) return ((Number) o).doubleValue();
        if (o instanceof Boolean) return ((Boolean) o) ? 1.0 : 0.0;
        return Double.parseDouble(pyStr(o).trim());
    }

    private String pyStr(Object o) {
        if (o == null) return "None";
        if (o instanceof Boolean) return ((Boolean) o) ? "True" : "False";
        if (o instanceof Double) {
            double d = (Double) o;
            return d == Math.rint(d) ? String.valueOf((long) d) : String.valueOf(d);
        }
        return String.valueOf(o);
    }

    private String unescapeString(String s) {
        return s.replace("\\n", "\n").replace("\\t", "\t").replace("\\r", "\r").replace("\\\"", "\"").replace("\\'", "'").replace("\\\\", "\\");
    }

    private boolean isSingleStringLiteral(String s, char q) {
        boolean esc = false;
        for (int i = 1; i < s.length() - 1; i++) {
            char c = s.charAt(i);
            if (esc) { esc = false; continue; }
            if (c == '\\') { esc = true; continue; }
            if (c == q) return false;
        }
        return true;
    }

    private boolean isWrappedInParens(String s) {
        if (!s.startsWith("(") || !s.endsWith(")")) return false;
        return matchingBracket(s, 0, '(', ')') == s.length() - 1;
    }

    private int matchingBracket(String s, int openIdx, char open, char close) {
        int depth = 0; boolean inS = false, inD = false, esc = false;
        for (int i = openIdx; i < s.length(); i++) {
            char c = s.charAt(i);
            if (esc) { esc = false; continue; }
            if (c == '\\' && (inS || inD)) { esc = true; continue; }
            if (c == '\'' && !inD) inS = !inS;
            else if (c == '"' && !inS) inD = !inD;
            else if (!inS && !inD) {
                if (c == open) depth++;
                else if (c == close && --depth == 0) return i;
            }
        }
        return -1;
    }

    private int findMatchingOpenFromEnd(String s, char open, char close) {
        int depth = 0; boolean inS = false, inD = false;
        for (int i = s.length() - 1; i >= 0; i--) {
            char c = s.charAt(i);
            if (c == '\'' && !inD && (i == 0 || s.charAt(i - 1) != '\\')) inS = !inS;
            else if (c == '"' && !inS && (i == 0 || s.charAt(i - 1) != '\\')) inD = !inD;
            else if (!inS && !inD) {
                if (c == close) depth++;
                else if (c == open && --depth == 0) return i;
            }
        }
        return -1;
    }

    private List<String> splitTopLevel(String s, char delim) {
        List<String> out = new ArrayList<String>();
        int d = 0, start = 0; boolean inS = false, inD = false, esc = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (esc) { esc = false; continue; }
            if (c == '\\' && (inS || inD)) { esc = true; continue; }
            if (c == '\'' && !inD) inS = !inS;
            else if (c == '"' && !inS) inD = !inD;
            else if (!inS && !inD) {
                if (c == '(' || c == '[' || c == '{') d++;
                else if (c == ')' || c == ']' || c == '}') d--;
                else if (c == delim && d == 0) { out.add(s.substring(start, i)); start = i + 1; }
            }
        }
        out.add(s.substring(start));
        return out;
    }

    private int findTopLevelKeyword(String s, String kw) {
        int d = 0; boolean inS = false, inD = false, esc = false;
        for (int i = 0; i <= s.length() - kw.length(); i++) {
            char c = s.charAt(i);
            if (esc) { esc = false; continue; }
            if (c == '\\' && (inS || inD)) { esc = true; continue; }
            if (c == '\'' && !inD) inS = !inS;
            else if (c == '"' && !inS) inD = !inD;
            else if (!inS && !inD) {
                if (c == '(' || c == '[' || c == '{') d++;
                else if (c == ')' || c == ']' || c == '}') d--;
                else if (d == 0 && s.startsWith(kw, i)) return i;
            }
        }
        return -1;
    }

    private int findTopLevelOp(String s, String op) { return findTopLevelKeyword(s, op); }

    private int findAssignmentEquals(String s) {
        int d = 0; boolean inS = false, inD = false, esc = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (esc) { esc = false; continue; }
            if (c == '\\' && (inS || inD)) { esc = true; continue; }
            if (c == '\'' && !inD) inS = !inS;
            else if (c == '"' && !inS) inD = !inD;
            else if (!inS && !inD) {
                if (c == '(' || c == '[' || c == '{') d++;
                else if (c == ')' || c == ']' || c == '}') d--;
                else if (c == '=' && d == 0) {
                    char prev = i > 0 ? s.charAt(i - 1) : ' ';
                    char next = i + 1 < s.length() ? s.charAt(i + 1) : ' ';
                    if (next != '=' && prev != '=' && prev != '!' && prev != '<' && prev != '>') return i;
                }
            }
        }
        return -1;
    }

    private int findLastTopLevelAddSub(String s) {
        int d = 0, last = -1; boolean inS = false, inD = false, esc = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (esc) { esc = false; continue; }
            if (c == '\\' && (inS || inD)) { esc = true; continue; }
            if (c == '\'' && !inD) inS = !inS;
            else if (c == '"' && !inS) inD = !inD;
            else if (!inS && !inD) {
                if (c == '(' || c == '[' || c == '{') d++;
                else if (c == ')' || c == ']' || c == '}') d--;
                else if (d == 0 && (c == '+' || c == '-') && i > 0) {
                    char p = s.charAt(i - 1);
                    if (p != '(' && p != '[' && p != ',' && p != '+' && p != '-' && p != '*' && p != '/' && p != '%' && p != '=' && p != ' ') last = i;
                    else if (p == ' ') {
                        String trimmed = s.substring(0, i).trim();
                        if (!trimmed.isEmpty()) {
                            char lc = trimmed.charAt(trimmed.length() - 1);
                            if (lc != '(' && lc != '[' && lc != ',' && lc != '+' && lc != '-' && lc != '*' && lc != '/' && lc != '=') last = i;
                        }
                    }
                }
            }
        }
        return last;
    }

    private int findLastTopLevelMulDiv(String s) {
        int d = 0, last = -1; boolean inS = false, inD = false, esc = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (esc) { esc = false; continue; }
            if (c == '\\' && (inS || inD)) { esc = true; continue; }
            if (c == '\'' && !inD) inS = !inS;
            else if (c == '"' && !inS) inD = !inD;
            else if (!inS && !inD) {
                if (c == '(' || c == '[' || c == '{') d++;
                else if (c == ')' || c == ']' || c == '}') d--;
                else if (d == 0 && (c == '*' || c == '/' || c == '%')) {
                    if (c == '*' && i + 1 < s.length() && s.charAt(i + 1) == '*') { i++; continue; }
                    if (c == '/' && i + 1 < s.length() && s.charAt(i + 1) == '/') { last = i; i++; continue; }
                    last = i;
                }
            }
        }
        return last;
    }

    private int findLastTopLevelDot(String s) {
        int d = 0, last = -1; boolean inS = false, inD = false, esc = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (esc) { esc = false; continue; }
            if (c == '\\' && (inS || inD)) { esc = true; continue; }
            if (c == '\'' && !inD) inS = !inS;
            else if (c == '"' && !inS) inD = !inD;
            else if (!inS && !inD) {
                if (c == '(' || c == '[' || c == '{') d++;
                else if (c == ')' || c == ']' || c == '}') d--;
                else if (c == '.' && d == 0) {
                    if (i > 0 && Character.isDigit(s.charAt(i - 1)) && i + 1 < s.length() && Character.isDigit(s.charAt(i + 1))) continue;
                    last = i;
                }
            }
        }
        return last;
    }
}
"""

    fun pythonRunnerActivityJava(pkg: String, appName: String, entryAssetPath: String): String {
        val safeTitle = NativeTemplateSources.escapeJava(appName)
        val safeEntry = NativeTemplateSources.escapeJava(entryAssetPath)
        return """package $pkg;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

public class MainActivity extends Activity {
    private static final String ENTRY_PY = "$safeEntry";
    private TextView consoleView;
    private ScrollView scrollView;
    private final StringBuilder outputBuffer = new StringBuilder();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(11, 17, 32));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(24, 24, 24, 16);
        header.setBackgroundColor(Color.rgb(15, 23, 42));
        TextView title = new TextView(this);
        title.setText("$safeTitle (Python)");
        title.setTextColor(Color.WHITE);
        title.setTextSize(17f);
        header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button runBtn = new Button(this); runBtn.setText("Run");
        runBtn.setOnClickListener(v -> runScript());
        Button copyBtn = new Button(this); copyBtn.setText("Copy");
        copyBtn.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Python Output", outputBuffer.toString()));
            Toast.makeText(this, "Copied output", Toast.LENGTH_SHORT).show();
        });
        header.addView(runBtn); header.addView(copyBtn);
        root.addView(header);

        scrollView = new ScrollView(this);
        consoleView = new TextView(this);
        consoleView.setPadding(24, 20, 24, 48);
        consoleView.setTypeface(Typeface.MONOSPACE);
        consoleView.setTextColor(Color.rgb(134, 239, 172));
        consoleView.setTextSize(14f);
        consoleView.setTextIsSelectable(true);
        scrollView.addView(consoleView);
        root.addView(scrollView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);
        runScript();
    }

    private void appendLine(String line) {
        synchronized (outputBuffer) { outputBuffer.append(line).append("\n"); }
        runOnUiThread(() -> {
            consoleView.setText(outputBuffer.toString());
            scrollView.post(() -> scrollView.fullScroll(ScrollView.FOCUS_DOWN));
        });
    }

    private String readAsset(String path) {
        try {
            InputStream in = getAssets().open(path);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192]; int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            return bos.toString("UTF-8");
        } catch (Throwable t) {
            return null;
        }
    }

    private void runScript() {
        synchronized (outputBuffer) { outputBuffer.setLength(0); }
        consoleView.setText("Running Python...\n");
        new Thread(() -> {
            String src = readAsset(ENTRY_PY);
            if (src == null) { appendLine("ERROR: Could not read " + ENTRY_PY); return; }
            MiniPythonEngine engine = new MiniPythonEngine(new MiniPythonEngine.IO() {
                @Override public void print(String text) { appendLine(text); }
                @Override public String input(String prompt) {
                    final CountDownLatch latch = new CountDownLatch(1);
                    final AtomicReference<String> res = new AtomicReference<String>("");
                    runOnUiThread(() -> {
                        EditText et = new EditText(MainActivity.this);
                        new AlertDialog.Builder(MainActivity.this)
                            .setTitle(prompt == null || prompt.isEmpty() ? "Python Input" : prompt)
                            .setView(et)
                            .setCancelable(false)
                            .setPositiveButton("OK", (d, w) -> { res.set(et.getText().toString()); latch.countDown(); })
                            .show();
                    });
                    try { latch.await(); } catch (InterruptedException ignored) {}
                    appendLine((prompt == null ? "" : prompt) + res.get());
                    return res.get();
                }
                @Override public String loadModule(String modName) {
                    return readAsset("py/" + modName + ".py");
                }
            });
            try {
                engine.exec(src);
                if (outputBuffer.length() == 0) appendLine("(Script finished with no output)");
            } catch (Throwable t) {
                appendLine("ERROR: " + (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage()));
            }
        }).start();
    }
}
"""
    }
}
