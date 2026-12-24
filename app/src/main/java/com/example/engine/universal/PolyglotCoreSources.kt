package com.example.engine.universal

/**
 * Shared pure-Java (ECJ -1.8, zero external deps) expression evaluator, builtin stdlib,
 * and interactive Android Runner Activity used by all Top-20 polyglot language runtimes
 * (C, C++, C#, Go, Rust, PHP, Ruby, Dart, Swift, Lua, Shell/Bash, R, Perl).
 */
object PolyglotCoreSources {

    fun polyglotRuntimeJava(pkg: String): String = """package $pkg;

import java.util.*;
import java.util.regex.*;

public class PolyglotRuntime {
    public interface IO {
        void print(String text);
        String input(String prompt);
        String loadFile(String name);
    }

    public static class UnsupportedException extends RuntimeException {
        public UnsupportedException(String msg) { super(msg); }
    }
    public static class ReturnSignal extends RuntimeException {
        public final Object value;
        public ReturnSignal(Object v) { this.value = v; }
    }
    public static class BreakSignal extends RuntimeException {}
    public static class ContinueSignal extends RuntimeException {}

    public static class UserFunc {
        public final String name;
        public final List<String> params;
        public final Object bodyAst;
        public UserFunc(String n, List<String> p, Object b) { name = n; params = p; bodyAst = b; }
    }

    public interface FuncCaller {
        Object call(String name, List<Object> args);
    }

    public static final int MAX_STEPS = 400000;

    public static boolean toBool(Object v) {
        if (v == null) return false;
        if (v instanceof Boolean) return ((Boolean) v).booleanValue();
        if (v instanceof Number) return ((Number) v).doubleValue() != 0.0;
        if (v instanceof String) {
            String s = (String) v;
            return !s.isEmpty() && !s.equals("0") && !s.equalsIgnoreCase("false");
        }
        if (v instanceof Collection) return !((Collection<?>) v).isEmpty();
        if (v instanceof Map) return !((Map<?, ?>) v).isEmpty();
        return true;
    }

    public static double toDouble(Object v) {
        if (v == null) return 0.0;
        if (v instanceof Number) return ((Number) v).doubleValue();
        if (v instanceof Boolean) return ((Boolean) v).booleanValue() ? 1.0 : 0.0;
        try { return Double.parseDouble(String.valueOf(v).trim()); } catch (Exception e) { return 0.0; }
    }

    public static long toLong(Object v) {
        if (v instanceof Long) return ((Long) v).longValue();
        if (v instanceof Integer) return ((Integer) v).longValue();
        return (long) toDouble(v);
    }

    public static boolean isIntLike(Object v) {
        return v instanceof Long || v instanceof Integer || v instanceof Short || v instanceof Byte;
    }

    public static Object num(double d) {
        if (!Double.isNaN(d) && !Double.isInfinite(d) && d == Math.rint(d) && Math.abs(d) < 9e15) {
            return Long.valueOf((long) d);
        }
        return Double.valueOf(d);
    }

    public static String stringify(Object v) {
        if (v == null) return "null";
        if (v instanceof Double) {
            double d = ((Double) v).doubleValue();
            if (!Double.isNaN(d) && !Double.isInfinite(d) && d == Math.rint(d) && Math.abs(d) < 9e15) {
                return String.valueOf((long) d);
            }
            return String.valueOf(d);
        }
        if (v instanceof List) {
            StringBuilder sb = new StringBuilder("[");
            List<?> l = (List<?>) v;
            for (int i = 0; i < l.size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append(stringify(l.get(i)));
            }
            return sb.append("]").toString();
        }
        if (v instanceof Map) {
            StringBuilder sb = new StringBuilder("{");
            int i = 0;
            for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) {
                if (i++ > 0) sb.append(", ");
                sb.append(e.getKey()).append(": ").append(stringify(e.getValue()));
            }
            return sb.append("}").toString();
        }
        return String.valueOf(v);
    }

    public static String formatPrintf(String fmt, List<Object> args) {
        StringBuilder sb = new StringBuilder();
        int ai = 0;
        for (int i = 0; i < fmt.length(); i++) {
            char c = fmt.charAt(i);
            if (c == '%' && i + 1 < fmt.length()) {
                i++;
                if (fmt.charAt(i) == '%') { sb.append('%'); continue; }
                StringBuilder spec = new StringBuilder("%");
                while (i < fmt.length() && "0123456789.-+ #".indexOf(fmt.charAt(i)) >= 0) {
                    spec.append(fmt.charAt(i++));
                }
                if (i < fmt.length()) {
                    char t = fmt.charAt(i);
                    Object arg = ai < args.size() ? args.get(ai++) : "";
                    try {
                        if (t == 'd' || t == 'i' || t == 'u' || t == 'x' || t == 'X' || t == 'o') {
                            sb.append(String.format(Locale.US, spec.append(t).toString(), Long.valueOf(toLong(arg))));
                        } else if (t == 'f' || t == 'g' || t == 'e' || t == 'F') {
                            sb.append(String.format(Locale.US, spec.append(t).toString(), Double.valueOf(toDouble(arg))));
                        } else if (t == 'c') {
                            if (arg instanceof Number) sb.append((char) toLong(arg));
                            else { String s = stringify(arg); sb.append(s.isEmpty() ? ' ' : s.charAt(0)); }
                        } else if (t == 'v') {
                            sb.append(stringify(arg));
                        } else {
                            sb.append(String.format(Locale.US, spec.append('s').toString(), stringify(arg)));
                        }
                    } catch (Exception e) {
                        sb.append(stringify(arg));
                    }
                }
            } else if (c == '\\' && i + 1 < fmt.length()) {
                char n = fmt.charAt(++i);
                if (n == 'n') sb.append('\n');
                else if (n == 't') sb.append('\t');
                else if (n == 'r') sb.append('\r');
                else sb.append(n);
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    public static String unescapeString(String raw) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\\' && i + 1 < raw.length()) {
                char n = raw.charAt(++i);
                if (n == 'n') sb.append('\n');
                else if (n == 't') sb.append('\t');
                else if (n == 'r') sb.append('\r');
                else sb.append(n);
            } else sb.append(c);
        }
        return sb.toString();
    }

    public static String interpolate(String raw, String lang, Map<String, Object> env, FuncCaller caller) {
        if ("swift".equals(lang) && raw.contains("\\(")) {
            StringBuilder sw = new StringBuilder();
            int k = 0;
            while (k < raw.length()) {
                if (raw.charAt(k) == '\\' && k + 1 < raw.length() && raw.charAt(k + 1) == '(') {
                    int end = findMatching(raw, k + 1, '(', ')');
                    if (end > k) {
                        sw.append(stringify(eval(raw.substring(k + 2, end), lang, env, caller)));
                        k = end + 1;
                        continue;
                    }
                }
                if (raw.charAt(k) == '\\' && k + 1 < raw.length()) {
                    char n = raw.charAt(k + 1);
                    if (n == 'n') sw.append('\n');
                    else if (n == 't') sw.append('\t');
                    else if (n == 'r') sw.append('\r');
                    else sw.append(n);
                    k += 2;
                    continue;
                }
                sw.append(raw.charAt(k++));
            }
            return sw.toString();
        }
        String s = unescapeString(raw);
        if ("rust".equals(lang)) return s;
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < s.length()) {
            // Ruby #{expr}
            if ("ruby".equals(lang) && s.charAt(i) == '#' && i + 1 < s.length() && s.charAt(i + 1) == '{') {
                int end = findMatching(s, i + 1, '{', '}');
                if (end > i) {
                    out.append(stringify(eval(s.substring(i + 2, end), lang, env, caller)));
                    i = end + 1; continue;
                }
            }
            // dollar-brace or brace (C# interpolated) or dollar-var (PHP/Dart/Perl/Shell)
            if (s.charAt(i) == '$' && i + 1 < s.length() && s.charAt(i + 1) == '{') {
                int end = findMatching(s, i + 1, '{', '}');
                if (end > i) {
                    out.append(stringify(eval(s.substring(i + 2, end), lang, env, caller)));
                    i = end + 1; continue;
                }
            }
            if (("php".equals(lang) || "dart".equals(lang) || "perl".equals(lang) || "shell".equals(lang))
                    && s.charAt(i) == '$' && i + 1 < s.length() && isIdentStart(s.charAt(i + 1))) {
                int j = i + 1;
                while (j < s.length() && isIdentPart(s.charAt(j))) j++;
                String vn = s.substring(i + 1, j);
                Object val = lookupVar(env, vn);
                out.append(val == null ? (s.substring(i, j)) : stringify(val));
                i = j; continue;
            }
            out.append(s.charAt(i++));
        }
        return out.toString();
    }

    public static Object lookupVar(Map<String, Object> env, String name) {
        if (env.containsKey(name)) return env.get(name);
        if (env.containsKey("$" + name)) return env.get("$" + name);
        String clean = name.startsWith("$") ? name.substring(1) : name;
        if (env.containsKey(clean)) return env.get(clean);
        return null;
    }

    public static boolean isIdentStart(char c) {
        return Character.isLetter(c) || c == '_' || c == '$';
    }
    public static boolean isIdentPart(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    public static int findMatching(String s, int openIdx, char openCh, char closeCh) {
        int depth = 0; boolean inS = false, inD = false;
        for (int i = openIdx; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && (inS || inD)) { i++; continue; }
            if (c == '\'' && !inD) inS = !inS;
            else if (c == '"' && !inS) inD = !inD;
            else if (!inS && !inD) {
                if (c == openCh) depth++;
                else if (c == closeCh) { depth--; if (depth == 0) return i; }
            }
        }
        return -1;
    }

    public static List<String> splitTopLevel(String s, char sep) {
        List<String> out = new ArrayList<String>();
        StringBuilder cur = new StringBuilder();
        int p = 0, b = 0, br = 0;
        boolean inS = false, inD = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && (inS || inD)) {
                cur.append(c);
                if (i + 1 < s.length()) cur.append(s.charAt(++i));
                continue;
            }
            if (c == '\'' && !inD) inS = !inS;
            else if (c == '"' && !inS) inD = !inD;
            else if (!inS && !inD) {
                if (c == '(') p++;
                else if (c == ')') p = Math.max(0, p - 1);
                else if (c == '[') b++;
                else if (c == ']') b = Math.max(0, b - 1);
                else if (c == '{') br++;
                else if (c == '}') br = Math.max(0, br - 1);
                else if (c == sep && p == 0 && b == 0 && br == 0) {
                    out.add(cur.toString().trim());
                    cur.setLength(0);
                    continue;
                }
            }
            cur.append(c);
        }
        String last = cur.toString().trim();
        if (!last.isEmpty() || !out.isEmpty()) out.add(last);
        return out;
    }

    public static Object eval(String exprRaw, String lang, Map<String, Object> env, FuncCaller caller) {
        if (exprRaw == null) return null;
        String e = exprRaw.trim();
        while (e.endsWith(";")) e = e.substring(0, e.length() - 1).trim();
        if (e.isEmpty()) return null;
        Parser p = new Parser(e, lang, env, caller);
        return p.parseTernary();
    }

    public static Object callBuiltin(String rawName, List<Object> args, IO io) {
        String name = rawName.toLowerCase(Locale.US);
        if (name.startsWith("math.") || name.startsWith("math::")) name = name.substring(5);
        if (name.startsWith("std::")) name = name.substring(5);
        if (name.startsWith("strings.")) name = name.substring(8);
        switch (name) {
            case "sqrt": return num(Math.sqrt(toDouble(arg(args, 0))));
            case "abs":
            case "fabs": return num(Math.abs(toDouble(arg(args, 0))));
            case "pow": return num(Math.pow(toDouble(arg(args, 0)), toDouble(arg(args, 1))));
            case "sin": return num(Math.sin(toDouble(arg(args, 0))));
            case "cos": return num(Math.cos(toDouble(arg(args, 0))));
            case "tan": return num(Math.tan(toDouble(arg(args, 0))));
            case "floor": return Long.valueOf((long) Math.floor(toDouble(arg(args, 0))));
            case "ceil": return Long.valueOf((long) Math.ceil(toDouble(arg(args, 0))));
            case "round": return Long.valueOf(Math.round(toDouble(arg(args, 0))));
            case "log": return num(Math.log(toDouble(arg(args, 0))));
            case "log10": return num(Math.log10(toDouble(arg(args, 0))));
            case "exp": return num(Math.exp(toDouble(arg(args, 0))));
            case "min": {
                double m = Double.POSITIVE_INFINITY;
                for (Object a : expandList(args)) m = Math.min(m, toDouble(a));
                return num(m == Double.POSITIVE_INFINITY ? 0 : m);
            }
            case "max": {
                double m = Double.NEGATIVE_INFINITY;
                for (Object a : expandList(args)) m = Math.max(m, toDouble(a));
                return num(m == Double.NEGATIVE_INFINITY ? 0 : m);
            }
            case "sum": {
                double s = 0;
                for (Object a : expandList(args)) s += toDouble(a);
                return num(s);
            }
            case "mean": {
                List<Object> items = expandList(args);
                if (items.isEmpty()) return Double.valueOf(0);
                double s = 0; for (Object a : items) s += toDouble(a);
                return num(s / items.size());
            }
            case "len":
            case "length":
            case "count":
            case "strlen":
            case "size": {
                Object a = arg(args, 0);
                if (a instanceof Collection) return Long.valueOf(((Collection<?>) a).size());
                if (a instanceof Map) return Long.valueOf(((Map<?, ?>) a).size());
                return Long.valueOf(stringify(a).length());
            }
            case "str":
            case "tostring":
            case "to_s":
            case "string": return stringify(arg(args, 0));
            case "int":
            case "atoi":
            case "parseint":
            case "to_i": return Long.valueOf(toLong(arg(args, 0)));
            case "float":
            case "double":
            case "atof":
            case "to_f": return Double.valueOf(toDouble(arg(args, 0)));
            case "upper":
            case "toupper":
            case "strtoupper":
            case "uc": return stringify(arg(args, 0)).toUpperCase(Locale.US);
            case "lower":
            case "tolower":
            case "strtolower":
            case "lc": return stringify(arg(args, 0)).toLowerCase(Locale.US);
            case "trim":
            case "strip":
            case "chomp": return stringify(arg(args, 0)).trim();
            case "substr":
            case "substring": {
                String s = stringify(arg(args, 0));
                int st = Math.max(0, Math.min(s.length(), (int) toLong(arg(args, 1))));
                int ln = args.size() > 2 ? (int) toLong(arg(args, 2)) : s.length() - st;
                return s.substring(st, Math.min(s.length(), st + Math.max(0, ln)));
            }
            case "explode":
            case "split": {
                String sep = stringify(arg(args, 0));
                String str = stringify(arg(args, 1));
                if (args.size() >= 2 && sep.length() > str.length()) { String tmp = sep; sep = str; str = tmp; }
                String[] parts = str.split(Pattern.quote(sep.isEmpty() ? " " : sep));
                return new ArrayList<Object>(Arrays.asList(parts));
            }
            case "implode":
            case "join": {
                String sep = stringify(arg(args, 0));
                Object lstObj = arg(args, 1);
                if (lstObj instanceof List) {
                    StringBuilder sb = new StringBuilder();
                    List<?> l = (List<?>) lstObj;
                    for (int i = 0; i < l.size(); i++) {
                        if (i > 0) sb.append(sep);
                        sb.append(stringify(l.get(i)));
                    }
                    return sb.toString();
                }
                return stringify(lstObj);
            }
            case "paste":
            case "paste0": {
                String sep = name.equals("paste0") ? "" : " ";
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < args.size(); i++) {
                    if (i > 0) sb.append(sep);
                    sb.append(stringify(args.get(i)));
                }
                return sb.toString();
            }
            case "c":
            case "array":
            case "list":
            case "make": return new ArrayList<Object>(args);
            case "append":
            case "push": {
                if (arg(args, 0) instanceof List) {
                    @SuppressWarnings("unchecked")
                    List<Object> list = (List<Object>) arg(args, 0);
                    for (int i = 1; i < args.size(); i++) list.add(args.get(i));
                    return list;
                }
                return arg(args, 0);
            }
            case "range":
            case "seq": {
                List<Object> out = new ArrayList<Object>();
                long a = 0, b = 0, step = 1;
                if (args.size() == 1) { a = name.equals("seq") ? 1 : 0; b = toLong(args.get(0)); }
                else if (args.size() >= 2) { a = toLong(args.get(0)); b = toLong(args.get(1)); }
                if (args.size() >= 3) step = toLong(args.get(2));
                if (step == 0) step = 1;
                long end = name.equals("seq") ? b + (step > 0 ? 1 : -1) : b;
                for (long x = a; (step > 0 ? x < end : x > end) && out.size() < 10000; x += step) {
                    out.add(Long.valueOf(x));
                }
                return out;
            }
            case "input":
            case "gets":
            case "readline":
            case "readlinesync":
            case "io.read": return io.input(args.isEmpty() ? "Enter input:" : stringify(args.get(0)));
            case "json_encode": return toJson(arg(args, 0));
            default: return SENTINEL_UNKNOWN;
        }
    }

    public static final Object SENTINEL_UNKNOWN = new Object();

    private static Object arg(List<Object> args, int idx) {
        return idx < args.size() ? args.get(idx) : null;
    }

    private static List<Object> expandList(List<Object> args) {
        List<Object> out = new ArrayList<Object>();
        for (Object a : args) {
            if (a instanceof List) out.addAll((List<?>) a);
            else out.add(a);
        }
        return out;
    }

    private static String toJson(Object v) {
        if (v == null) return "null";
        if (v instanceof Boolean || v instanceof Number) return stringify(v);
        if (v instanceof String) return "\"" + ((String) v).replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
        if (v instanceof List) {
            StringBuilder sb = new StringBuilder("[");
            List<?> l = (List<?>) v;
            for (int i = 0; i < l.size(); i++) { if (i > 0) sb.append(","); sb.append(toJson(l.get(i))); }
            return sb.append("]").toString();
        }
        if (v instanceof Map) {
            StringBuilder sb = new StringBuilder("{");
            int i = 0;
            for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) {
                if (i++ > 0) sb.append(",");
                sb.append("\"").append(e.getKey()).append("\":").append(toJson(e.getValue()));
            }
            return sb.append("}").toString();
        }
        return "\"" + stringify(v) + "\"";
    }

    private static class Parser {
        final String s;
        final String lang;
        final Map<String, Object> env;
        final FuncCaller caller;
        int pos = 0;

        Parser(String s, String lang, Map<String, Object> env, FuncCaller caller) {
            this.s = s; this.lang = lang; this.env = env; this.caller = caller;
        }

        void skipWs() { while (pos < s.length() && Character.isWhitespace(s.charAt(pos))) pos++; }
        boolean peek(String tok) {
            skipWs();
            if (!s.startsWith(tok, pos)) return false;
            if (Character.isLetter(tok.charAt(0))) {
                int end = pos + tok.length();
                if (end < s.length() && isIdentPart(s.charAt(end))) return false;
            }
            return true;
        }
        boolean match(String tok) { if (peek(tok)) { pos += tok.length(); return true; } return false; }

        Object parseTernary() {
            Object cond = parseOr();
            skipWs();
            if (pos < s.length() && s.charAt(pos) == '?') {
                pos++;
                Object tVal = parseTernary();
                match(":");
                Object fVal = parseTernary();
                return toBool(cond) ? tVal : fVal;
            }
            return cond;
        }

        Object parseOr() {
            Object left = parseAnd();
            while (match("||") || match("or")) {
                Object right = parseAnd();
                left = Boolean.valueOf(toBool(left) || toBool(right));
            }
            return left;
        }

        Object parseAnd() {
            Object left = parseEq();
            while (match("&&") || match("and")) {
                Object right = parseEq();
                left = Boolean.valueOf(toBool(left) && toBool(right));
            }
            return left;
        }

        Object parseEq() {
            Object left = parseCmp();
            while (true) {
                if (match("===") || match("==")) left = Boolean.valueOf(equalsVal(left, parseCmp()));
                else if (match("!==") || match("!=")) left = Boolean.valueOf(!equalsVal(left, parseCmp()));
                else break;
            }
            return left;
        }

        Object parseCmp() {
            Object left = parseAdd();
            while (true) {
                if (match("<=")) left = Boolean.valueOf(toDouble(left) <= toDouble(parseAdd()));
                else if (match(">=")) left = Boolean.valueOf(toDouble(left) >= toDouble(parseAdd()));
                else if (match("<")) left = Boolean.valueOf(toDouble(left) < toDouble(parseAdd()));
                else if (match(">")) left = Boolean.valueOf(toDouble(left) > toDouble(parseAdd()));
                else break;
            }
            return left;
        }

        Object parseAdd() {
            Object left = parseMul();
            while (true) {
                skipWs();
                if (pos < s.length() && s.charAt(pos) == '+') {
                    pos++;
                    Object right = parseMul();
                    if (left instanceof String || right instanceof String) left = stringify(left) + stringify(right);
                    else left = num(toDouble(left) + toDouble(right));
                } else if (pos < s.length() && s.charAt(pos) == '-' && !s.startsWith("->", pos)) {
                    pos++;
                    Object right = parseMul();
                    left = num(toDouble(left) - toDouble(right));
                } else if (match("..")) {
                    Object right = parseMul();
                    left = stringify(left) + stringify(right);
                } else if ("php".equals(lang) && pos < s.length() && s.charAt(pos) == '.' &&
                        (pos + 1 >= s.length() || !Character.isDigit(s.charAt(pos + 1)))) {
                    pos++;
                    Object right = parseMul();
                    left = stringify(left) + stringify(right);
                } else break;
            }
            return left;
        }

        Object parseMul() {
            Object left = parsePow();
            while (true) {
                skipWs();
                if (pos < s.length() && s.charAt(pos) == '*' && !s.startsWith("**", pos)) {
                    pos++; left = num(toDouble(left) * toDouble(parsePow()));
                } else if (match("//")) {
                    double r = toDouble(parsePow());
                    left = Long.valueOf(r == 0 ? 0L : (long) Math.floor(toDouble(left) / r));
                } else if (pos < s.length() && s.charAt(pos) == '/') {
                    pos++;
                    Object rightObj = parsePow();
                    double r = toDouble(rightObj);
                    if (r == 0.0) throw new ArithmeticException("Division by zero");
                    if (("c".equals(lang) || "cpp".equals(lang) || "go".equals(lang) || "rust".equals(lang) || "csharp".equals(lang))
                            && isIntLike(left) && isIntLike(rightObj)) {
                        left = Long.valueOf(toLong(left) / toLong(rightObj));
                    } else {
                        left = num(toDouble(left) / r);
                    }
                } else if (pos < s.length() && s.charAt(pos) == '%') {
                    pos++;
                    double r = toDouble(parsePow());
                    left = r == 0.0 ? Long.valueOf(0L) : num(toDouble(left) % r);
                } else break;
            }
            return left;
        }

        Object parsePow() {
            Object left = parseUnary();
            if (match("**") || match("^")) {
                Object right = parsePow();
                left = num(Math.pow(toDouble(left), toDouble(right)));
            }
            return left;
        }

        Object parseUnary() {
            skipWs();
            if (match("!") || match("not")) return Boolean.valueOf(!toBool(parseUnary()));
            if (pos < s.length() && s.charAt(pos) == '-') { pos++; return num(-toDouble(parseUnary())); }
            if (pos < s.length() && s.charAt(pos) == '+') { pos++; return num(toDouble(parseUnary())); }
            if (pos < s.length() && s.charAt(pos) == '#') {
                pos++;
                Object v = parseUnary();
                if (v instanceof List) return Long.valueOf(((List<?>) v).size());
                if (v instanceof Map) return Long.valueOf(((Map<?, ?>) v).size());
                return Long.valueOf(stringify(v).length());
            }
            if (pos < s.length() && (s.charAt(pos) == '*' || s.charAt(pos) == '&')) {
                // C/Rust ref/deref hint skipped transparently in subset interpreter
                pos++;
                return parseUnary();
            }
            return parsePostfix();
        }

        Object parsePostfix() {
            Object val = parsePrimary();
            while (true) {
                skipWs();
                if (pos < s.length() && s.charAt(pos) == '[') {
                    int end = findMatching(s, pos, '[', ']');
                    if (end < 0) break;
                    String inner = s.substring(pos + 1, end);
                    pos = end + 1;
                    int idx = (int) toLong(eval(inner, lang, env, caller));
                    if ("lua".equals(lang) || "r".equals(lang)) idx -= 1;
                    if (val instanceof List) {
                        List<?> l = (List<?>) val;
                        if (idx < 0) idx += l.size();
                        val = (idx >= 0 && idx < l.size()) ? l.get(idx) : null;
                    } else if (val instanceof Map) {
                        Object key = eval(inner, lang, env, caller);
                        val = ((Map<?, ?>) val).get(stringify(key));
                    } else if (val instanceof String) {
                        String st = (String) val;
                        if (idx < 0) idx += st.length();
                        val = (idx >= 0 && idx < st.length()) ? String.valueOf(st.charAt(idx)) : "";
                    }
                } else if (pos < s.length() && s.charAt(pos) == '.' && pos + 1 < s.length() && Character.isLetter(s.charAt(pos + 1))) {
                    int dot = pos; pos++;
                    int st = pos;
                    while (pos < s.length() && isIdentPart(s.charAt(pos))) pos++;
                    String prop = s.substring(st, pos);
                    skipWs();
                    if (pos < s.length() && s.charAt(pos) == '(') {
                        int end = findMatching(s, pos, '(', ')');
                        String argStr = end > pos ? s.substring(pos + 1, end) : "";
                        pos = end > pos ? end + 1 : s.length();
                        List<Object> mArgs = new ArrayList<Object>();
                        if (!argStr.trim().isEmpty()) {
                            for (String a : splitTopLevel(argStr, ',')) mArgs.add(eval(a, lang, env, caller));
                        }
                        val = invokeMethod(val, prop, mArgs);
                    } else {
                        if ("length".equalsIgnoreCase(prop) || "size".equalsIgnoreCase(prop) || "count".equalsIgnoreCase(prop)) {
                            if (val instanceof Collection) val = Long.valueOf(((Collection<?>) val).size());
                            else val = Long.valueOf(stringify(val).length());
                        } else if (val instanceof Map) {
                            val = ((Map<?, ?>) val).get(prop);
                        } else {
                            pos = dot; break;
                        }
                    }
                } else break;
            }
            return val;
        }

        Object invokeMethod(Object target, String m, List<Object> args) {
            if (target instanceof List) {
                @SuppressWarnings("unchecked")
                List<Object> l = (List<Object>) target;
                if ("push".equals(m) || "append".equals(m) || "add".equals(m)) {
                    for (Object a : args) l.add(a);
                    return l;
                }
                if ("pop".equals(m)) return l.isEmpty() ? null : l.remove(l.size() - 1);
                if ("len".equals(m) || "length".equals(m) || "size".equals(m) || "count".equals(m)) return Long.valueOf(l.size());
                if ("join".equals(m)) {
                    String sep = args.isEmpty() ? "," : stringify(args.get(0));
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < l.size(); i++) { if (i > 0) sb.append(sep); sb.append(stringify(l.get(i))); }
                    return sb.toString();
                }
            }
            String s = stringify(target);
            if ("len".equals(m) || "length".equals(m) || "size".equals(m)) return Long.valueOf(s.length());
            if ("upper".equals(m) || "toupper".equals(m) || "toUpperCase".equals(m) || "upcase".equals(m)) return s.toUpperCase(Locale.US);
            if ("lower".equals(m) || "tolower".equals(m) || "toLowerCase".equals(m) || "downcase".equals(m)) return s.toLowerCase(Locale.US);
            if ("trim".equals(m) || "strip".equals(m)) return s.trim();
            if ("contains".equals(m)) return Boolean.valueOf(s.contains(args.isEmpty() ? "" : stringify(args.get(0))));
            if ("replace".equals(m) && args.size() >= 2) return s.replace(stringify(args.get(0)), stringify(args.get(1)));
            if ("split".equals(m)) {
                String sep = args.isEmpty() ? " " : stringify(args.get(0));
                return new ArrayList<Object>(Arrays.asList(s.split(Pattern.quote(sep))));
            }
            if ("to_s".equals(m) || "toString".equals(m)) return s;
            if ("to_i".equals(m)) return Long.valueOf(toLong(s));
            if ("to_f".equals(m)) return Double.valueOf(toDouble(s));
            return target;
        }

        Object parsePrimary() {
            skipWs();
            if (pos >= s.length()) return null;
            char c = s.charAt(pos);
            // C# interpolated string $"..."
            if (c == '$' && pos + 1 < s.length() && s.charAt(pos + 1) == '"') {
                pos += 2;
                StringBuilder sb = new StringBuilder();
                while (pos < s.length() && s.charAt(pos) != '"') {
                    if (s.charAt(pos) == '{') {
                        int end = findMatching(s, pos, '{', '}');
                        if (end > pos) {
                            sb.append(stringify(eval(s.substring(pos + 1, end), lang, env, caller)));
                            pos = end + 1; continue;
                        }
                    }
                    sb.append(s.charAt(pos++));
                }
                if (pos < s.length()) pos++;
                return sb.toString();
            }
            if (c == '"' || c == '\'') {
                char q = c; pos++;
                StringBuilder sb = new StringBuilder();
                while (pos < s.length() && s.charAt(pos) != q) {
                    if (s.charAt(pos) == '\\' && pos + 1 < s.length()) {
                        sb.append(s.charAt(pos++));
                    }
                    sb.append(s.charAt(pos++));
                }
                if (pos < s.length()) pos++;
                return q == '"' ? interpolate(sb.toString(), lang, env, caller) : unescapeString(sb.toString());
            }
            if (c == '(') {
                int end = findMatching(s, pos, '(', ')');
                if (end > pos) {
                    String inner = s.substring(pos + 1, end);
                    pos = end + 1;
                    // Handle C cast like (int)x or (double)x
                    if (inner.matches("(int|long|double|float|char|string|String|i32|i64|f64|f32)")) {
                        Object v = parseUnary();
                        if (inner.equals("int") || inner.equals("long") || inner.equals("i32") || inner.equals("i64")) return Long.valueOf(toLong(v));
                        if (inner.equals("double") || inner.equals("float") || inner.equals("f64") || inner.equals("f32")) return Double.valueOf(toDouble(v));
                        return stringify(v);
                    }
                    return eval(inner, lang, env, caller);
                }
            }
            if (c == '[') {
                int end = findMatching(s, pos, '[', ']');
                String inner = end > pos ? s.substring(pos + 1, end) : "";
                pos = end > pos ? end + 1 : s.length();
                List<Object> list = new ArrayList<Object>();
                if (!inner.trim().isEmpty()) {
                    for (String item : splitTopLevel(inner, ',')) list.add(eval(item, lang, env, caller));
                }
                return list;
            }
            if (c == '{') {
                int end = findMatching(s, pos, '{', '}');
                String inner = end > pos ? s.substring(pos + 1, end) : "";
                pos = end > pos ? end + 1 : s.length();
                if (inner.contains(":") || inner.contains("=>")) {
                    Map<String, Object> m = new LinkedHashMap<String, Object>();
                    for (String entry : splitTopLevel(inner, ',')) {
                        String sep = entry.contains("=>") ? "=>" : ":";
                        int idx = entry.indexOf(sep);
                        if (idx > 0) {
                            Object k = eval(entry.substring(0, idx), lang, env, caller);
                            Object v = eval(entry.substring(idx + sep.length()), lang, env, caller);
                            m.put(stringify(k), v);
                        }
                    }
                    return m;
                }
                List<Object> arr = new ArrayList<Object>();
                if (!inner.trim().isEmpty()) {
                    for (String item : splitTopLevel(inner, ',')) arr.add(eval(item, lang, env, caller));
                }
                return arr;
            }
            if (Character.isDigit(c)) {
                int st = pos;
                boolean isFloat = false;
                while (pos < s.length() && (Character.isDigit(s.charAt(pos)) || s.charAt(pos) == '.')) {
                    if (s.charAt(pos) == '.') {
                        if (pos + 1 < s.length() && s.charAt(pos + 1) == '.') break;
                        isFloat = true;
                    }
                    pos++;
                }
                String numStr = s.substring(st, pos);
                while (pos < s.length() && "fFdDlLuU".indexOf(s.charAt(pos)) >= 0) pos++;
                try {
                    return isFloat ? Double.valueOf(Double.parseDouble(numStr)) : Long.valueOf(Long.parseLong(numStr));
                } catch (Exception e) { return Double.valueOf(0.0); }
            }
            if (isIdentStart(c)) {
                int st = pos;
                pos++;
                while (pos < s.length() && (isIdentPart(s.charAt(pos)) ||
                        (s.charAt(pos) == ':' && pos + 1 < s.length() && s.charAt(pos + 1) == ':' && ++pos > 0) ||
                        s.charAt(pos) == '!')) {
                    if (s.charAt(pos) == '!') { pos++; break; }
                    pos++;
                }
                String ident = s.substring(st, pos);
                // Handle dotted library calls like math.Sqrt / Math.sqrt / fmt.Sprintf / std.io
                while (pos < s.length() && s.charAt(pos) == '.' && pos + 1 < s.length() && Character.isLetter(s.charAt(pos + 1))) {
                    String saved = ident;
                    int p2 = pos + 1;
                    while (p2 < s.length() && isIdentPart(s.charAt(p2))) p2++;
                    String nextPart = s.substring(pos + 1, p2);
                    if (saved.equalsIgnoreCase("math") || saved.equalsIgnoreCase("strings") ||
                            saved.equalsIgnoreCase("fmt") || saved.equalsIgnoreCase("io") ||
                            saved.equalsIgnoreCase("console") || saved.equalsIgnoreCase("stdin")) {
                        ident = saved + "." + nextPart;
                        pos = p2;
                    } else break;
                }
                if (ident.equals("true") || ident.equals("TRUE") || ident.equals("True")) return Boolean.TRUE;
                if (ident.equals("false") || ident.equals("FALSE") || ident.equals("False")) return Boolean.FALSE;
                if (ident.equals("null") || ident.equals("nil") || ident.equals("None") || ident.equals("NULL")) return null;
                if (ident.equalsIgnoreCase("math.pi") || ident.equalsIgnoreCase("M_PI")) return Double.valueOf(Math.PI);
                if (ident.equalsIgnoreCase("math.e")) return Double.valueOf(Math.E);

                // vec![...] macro in Rust
                skipWs();
                if (ident.equals("vec!") && pos < s.length() && s.charAt(pos) == '[') {
                    int end = findMatching(s, pos, '[', ']');
                    String inner = end > pos ? s.substring(pos + 1, end) : "";
                    pos = end > pos ? end + 1 : s.length();
                    List<Object> list = new ArrayList<Object>();
                    if (!inner.trim().isEmpty()) {
                        for (String item : splitTopLevel(inner, ',')) list.add(eval(item, lang, env, caller));
                    }
                    return list;
                }
                // Go typed slice literal []int{...}
                if (pos < s.length() && s.charAt(pos) == '(') {
                    int end = findMatching(s, pos, '(', ')');
                    String argStr = end > pos ? s.substring(pos + 1, end) : "";
                    pos = end > pos ? end + 1 : s.length();
                    List<Object> args = new ArrayList<Object>();
                    if (!argStr.trim().isEmpty()) {
                        for (String a : splitTopLevel(argStr, ',')) args.add(eval(a, lang, env, caller));
                    }
                    if (caller != null) return caller.call(ident, args);
                    return null;
                }
                return lookupVar(env, ident);
            }
            pos++;
            return null;
        }

        boolean equalsVal(Object a, Object b) {
            if (a == null && b == null) return true;
            if (a == null || b == null) return false;
            if (a instanceof Number && b instanceof Number) return Math.abs(toDouble(a) - toDouble(b)) < 1e-9;
            return stringify(a).equals(stringify(b));
        }
    }
}
"""

    fun polyglotRunnerActivityJava(
        pkg: String,
        appName: String,
        langId: String,
        langDisplay: String,
        entryAssetPath: String,
        engineClassName: String,
        autoFixNotes: List<String>,
        preferWebOutput: Boolean = false
    ): String {
        val safeTitle = NativeTemplateSources.escapeJava(appName)
        val safeLang = NativeTemplateSources.escapeJava(langDisplay)
        val safeEntry = NativeTemplateSources.escapeJava(entryAssetPath)
        val safeNotes = NativeTemplateSources.escapeJava(autoFixNotes.joinToString("\n• "))
        return """package $pkg;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebView;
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
    private static final String ENTRY_ASSET = "$safeEntry";
    private static final String LANG_ID = "$langId";
    private static final String AUTO_FIX_NOTES = "$safeNotes";
    private static final boolean PREFER_WEB = $preferWebOutput;

    private String currentCode = "";
    private TextView consoleView;
    private WebView webView;
    private ScrollView consoleScroll;
    private final StringBuilder outputBuf = new StringBuilder();
    private boolean showingWeb = PREFER_WEB;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(15, 23, 42));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(24, 24, 16, 16);
        header.setBackgroundColor(Color.rgb(30, 41, 59));

        TextView title = new TextView(this);
        title.setText("$safeTitle ($safeLang)");
        title.setTextColor(Color.WHITE);
        title.setTextSize(16f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button runBtn = new Button(this);
        runBtn.setText("Run");
        runBtn.setOnClickListener(v -> runCurrentCode());
        Button editBtn = new Button(this);
        editBtn.setText("Edit");
        editBtn.setOnClickListener(v -> openEditorDialog());
        Button copyBtn = new Button(this);
        copyBtn.setText("Copy");
        copyBtn.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("$safeTitle Output", outputBuf.toString()));
            Toast.makeText(this, "Output copied", Toast.LENGTH_SHORT).show();
        });
        header.addView(runBtn);
        header.addView(editBtn);
        header.addView(copyBtn);
        root.addView(header);

        if (!AUTO_FIX_NOTES.isEmpty()) {
            TextView banner = new TextView(this);
            banner.setText("Auto-Fixed:\n• " + AUTO_FIX_NOTES);
            banner.setTextColor(Color.rgb(254, 243, 199));
            banner.setBackgroundColor(Color.rgb(120, 53, 15));
            banner.setTextSize(12f);
            banner.setPadding(20, 12, 20, 12);
            root.addView(banner);
        }

        consoleScroll = new ScrollView(this);
        consoleView = new TextView(this);
        consoleView.setTextColor(Color.rgb(226, 232, 240));
        consoleView.setTypeface(Typeface.MONOSPACE);
        consoleView.setTextSize(13f);
        consoleView.setPadding(24, 20, 24, 32);
        consoleView.setTextIsSelectable(true);
        consoleScroll.addView(consoleView);
        root.addView(consoleScroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        if (PREFER_WEB) {
            webView = new WebView(this);
            webView.getSettings().setJavaScriptEnabled(true);
            root.addView(webView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
            consoleScroll.setVisibility(View.GONE);
        }

        setContentView(root);
        currentCode = readAssetText(ENTRY_ASSET);
        runCurrentCode();
    }

    private String readAssetText(String path) {
        try {
            InputStream in = getAssets().open(path);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            return bos.toString("UTF-8");
        } catch (Throwable t) {
            return "";
        }
    }

    private void openEditorDialog() {
        EditText ed = new EditText(this);
        ed.setText(currentCode);
        ed.setTypeface(Typeface.MONOSPACE);
        ed.setTextSize(12f);
        ed.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        ScrollView sv = new ScrollView(this);
        sv.addView(ed);
        new AlertDialog.Builder(this)
            .setTitle("Edit & Re-Run ($safeLang)")
            .setView(sv)
            .setPositiveButton("Run", (d, w) -> {
                currentCode = ed.getText().toString();
                runCurrentCode();
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    private void appendOut(final String text) {
        synchronized (outputBuf) {
            outputBuf.append(text);
        }
        runOnUiThread(() -> consoleView.setText(outputBuf.toString()));
    }

    private String askInput(final String prompt) {
        final AtomicReference<String> res = new AtomicReference<String>("");
        final CountDownLatch latch = new CountDownLatch(1);
        runOnUiThread(() -> {
            EditText box = new EditText(this);
            new AlertDialog.Builder(this)
                .setTitle(prompt == null || prompt.isEmpty() ? "Input" : prompt)
                .setView(box)
                .setCancelable(false)
                .setPositiveButton("OK", (d, w) -> { res.set(box.getText().toString()); latch.countDown(); })
                .show();
        });
        try { latch.await(); } catch (InterruptedException ignored) {}
        return res.get();
    }

    private void runCurrentCode() {
        synchronized (outputBuf) { outputBuf.setLength(0); }
        consoleView.setText("Running $safeLang…\n");
        final String code = currentCode;
        new Thread(() -> {
            try {
                PolyglotRuntime.IO io = new PolyglotRuntime.IO() {
                    @Override public void print(String text) { appendOut(text); }
                    @Override public String input(String prompt) { return askInput(prompt); }
                    @Override public String loadFile(String name) { return readAssetText(name); }
                };
                new $engineClassName(LANG_ID, io).exec(code);
                if (PREFER_WEB && webView != null) {
                    final String html = outputBuf.toString();
                    runOnUiThread(() -> {
                        if (html.contains("<")) {
                            webView.setVisibility(View.VISIBLE);
                            consoleScroll.setVisibility(View.GONE);
                            webView.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null);
                        } else {
                            webView.setVisibility(View.GONE);
                            consoleScroll.setVisibility(View.VISIBLE);
                        }
                    });
                } else if (outputBuf.length() == 0) {
                    appendOut("(Finished with no output)\n");
                }
            } catch (Throwable t) {
                if (PREFER_WEB && webView != null) {
                    runOnUiThread(() -> {
                        webView.setVisibility(View.GONE);
                        consoleScroll.setVisibility(View.VISIBLE);
                    });
                }
                appendOut("\n[ERROR] " + t.getMessage() + "\n");
            }
        }).start();
    }
}
"""
    }
}
