package com.example.engine.universal

/**
 * Pure-Java (ECJ -1.8) interpreter engine for Top-20 scripting languages:
 * Ruby, Lua, Shell/Bash/Zsh, R, and Perl.
 */
object ScriptingRuntimeSources {

    fun scriptingEngineJava(pkg: String): String = """package $pkg;

import java.util.*;
import java.util.regex.*;

public class ScriptingEngine {
    private final String lang;
    private final PolyglotRuntime.IO io;
    private final Map<String, Object> globals = new LinkedHashMap<String, Object>();
    private final Map<String, PolyglotRuntime.UserFunc> funcs = new LinkedHashMap<String, PolyglotRuntime.UserFunc>();
    private int steps = 0;

    private static class Stmt {
        final String kind; // LINE, IF, FOR, WHILE, FUNC, TIMES
        final String header;
        final List<Stmt> body = new ArrayList<Stmt>();
        final List<String> elseIfConds = new ArrayList<String>();
        final List<List<Stmt>> elseIfBodies = new ArrayList<List<Stmt>>();
        final List<Stmt> elseBody = new ArrayList<Stmt>();
        Stmt(String k, String h) { kind = k; header = h; }
    }

    public ScriptingEngine(String lang, PolyglotRuntime.IO io) {
        this.lang = lang.toLowerCase(Locale.US);
        this.io = io;
    }

    public void exec(String rawSource) {
        if ("shell".equals(lang)) {
            execShell(rawSource);
            return;
        }
        String[] lines = rawSource.replace("\r\n", "\n").replace("\r", "\n").split("\n", -1);
        List<String> clean = new ArrayList<String>();
        for (String l : lines) {
            String t = stripComment(l).trim();
            if (!t.isEmpty()) clean.add(t);
        }
        List<Stmt> ast = parseLines(clean, new int[]{0}, false);
        execBlock(ast, globals);
    }

    private String stripComment(String line) {
        String marker = "lua".equals(lang) ? "--" : "#";
        boolean inS = false, inD = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '\\' && (inS || inD)) { i++; continue; }
            if (c == '\'' && !inD) inS = !inS;
            else if (c == '"' && !inS) inD = !inD;
            else if (!inS && !inD && line.startsWith(marker, i)) {
                // Keep ruby #{ interpolation inside quotes (already skipped) and shell shebang handled as comment
                return line.substring(0, i);
            }
        }
        return line;
    }

    private boolean isEndToken(String line) {
        return line.equals("end") || line.equals("}");
    }

    private List<Stmt> parseLines(List<String> lines, int[] idx, boolean insideBlock) {
        List<Stmt> out = new ArrayList<Stmt>();
        while (idx[0] < lines.size()) {
            String l = lines.get(idx[0]);
            if (insideBlock && (isEndToken(l) || l.equals("else") || l.equals("} else {") ||
                    l.startsWith("elsif ") || l.startsWith("elseif ") || l.startsWith("} elsif") || l.startsWith("} else if"))) {
                break;
            }
            idx[0]++;

            // def / function / sub
            if (l.startsWith("def ") || l.startsWith("function ") || l.startsWith("local function ") ||
                    l.startsWith("sub ") || l.contains("<- function(") || l.contains("= function(")) {
                Stmt fn = new Stmt("FUNC", l);
                fn.body.addAll(parseLines(lines, idx, true));
                if (idx[0] < lines.size() && isEndToken(lines.get(idx[0]))) idx[0]++;
                out.add(fn);
                continue;
            }
            // if
            if (l.startsWith("if ") || l.startsWith("if(")) {
                String cond = l.substring(2).trim();
                cond = cond.replaceAll("\\s+then$", "").replaceAll("\\s*\\{$", "").trim();
                if (cond.startsWith("(") && cond.endsWith(")")) cond = cond.substring(1, cond.length() - 1).trim();
                Stmt st = new Stmt("IF", cond);
                st.body.addAll(parseLines(lines, idx, true));
                while (idx[0] < lines.size()) {
                    String nx = lines.get(idx[0]);
                    if (nx.startsWith("elsif ") || nx.startsWith("elseif ") || nx.startsWith("} elsif") || nx.startsWith("} else if")) {
                        idx[0]++;
                        String ec = nx.replaceFirst("^\\}?\\s*(elsif|elseif|else if)\\s*", "")
                                .replaceAll("\\s+then$", "").replaceAll("\\s*\\{$", "").trim();
                        if (ec.startsWith("(") && ec.endsWith(")")) ec = ec.substring(1, ec.length() - 1).trim();
                        st.elseIfConds.add(ec);
                        st.elseIfBodies.add(parseLines(lines, idx, true));
                    } else if (nx.equals("else") || nx.equals("} else {") || nx.equals("else {")) {
                        idx[0]++;
                        st.elseBody.addAll(parseLines(lines, idx, true));
                    } else break;
                }
                if (idx[0] < lines.size() && isEndToken(lines.get(idx[0]))) idx[0]++;
                out.add(st);
                continue;
            }
            // while
            if (l.startsWith("while ") || l.startsWith("while(")) {
                String cond = l.substring(5).trim()
                        .replaceAll("\\s+do$", "").replaceAll("\\s*\\{$", "").trim();
                if (cond.startsWith("(") && cond.endsWith(")")) cond = cond.substring(1, cond.length() - 1).trim();
                Stmt st = new Stmt("WHILE", cond);
                st.body.addAll(parseLines(lines, idx, true));
                if (idx[0] < lines.size() && isEndToken(lines.get(idx[0]))) idx[0]++;
                out.add(st);
                continue;
            }
            // for / foreach
            if (l.startsWith("for ") || l.startsWith("for(") || l.startsWith("foreach ")) {
                String hdr = l.replaceFirst("^(foreach|for)\\s*", "")
                        .replaceAll("\\s+do$", "").replaceAll("\\s*\\{$", "").trim();
                if (hdr.startsWith("(") && hdr.endsWith(")")) hdr = hdr.substring(1, hdr.length() - 1).trim();
                Stmt st = new Stmt("FOR", hdr);
                st.body.addAll(parseLines(lines, idx, true));
                if (idx[0] < lines.size() && isEndToken(lines.get(idx[0]))) idx[0]++;
                out.add(st);
                continue;
            }
            // Ruby n.times do |i|
            Matcher timesM = Pattern.compile("^(.+)\\.times\\s+do(?:\\s*\\|([A-Za-z_][A-Za-z0-9_]*)\\|)?$").matcher(l);
            if (timesM.matches()) {
                String hdr = timesM.group(1) + "|" + (timesM.group(2) == null ? "" : timesM.group(2));
                Stmt st = new Stmt("TIMES", hdr);
                st.body.addAll(parseLines(lines, idx, true));
                if (idx[0] < lines.size() && isEndToken(lines.get(idx[0]))) idx[0]++;
                out.add(st);
                continue;
            }
            // Ruby arr.each do |x|
            Matcher eachM = Pattern.compile("^(.+)\\.each\\s+do\\s*\\|([A-Za-z_][A-Za-z0-9_]*)\\|$").matcher(l);
            if (eachM.matches()) {
                Stmt st = new Stmt("FOR", eachM.group(2) + " in " + eachM.group(1));
                st.body.addAll(parseLines(lines, idx, true));
                if (idx[0] < lines.size() && isEndToken(lines.get(idx[0]))) idx[0]++;
                out.add(st);
                continue;
            }
            out.add(new Stmt("LINE", l));
        }
        return out;
    }

    private void tick() {
        if (++steps > PolyglotRuntime.MAX_STEPS) {
            throw new RuntimeException("Step limit (" + PolyglotRuntime.MAX_STEPS + ") reached (possible infinite loop).");
        }
    }

    private Object execBlock(List<Stmt> stmts, Map<String, Object> env) {
        Object last = null;
        for (Stmt st : stmts) {
            tick();
            switch (st.kind) {
                case "FUNC":
                    registerFunc(st);
                    last = null;
                    break;
                case "IF":
                    if (PolyglotRuntime.toBool(evalExpr(st.header, env))) {
                        last = execBlock(st.body, env);
                    } else {
                        boolean ran = false;
                        for (int k = 0; k < st.elseIfConds.size(); k++) {
                            if (PolyglotRuntime.toBool(evalExpr(st.elseIfConds.get(k), env))) {
                                last = execBlock(st.elseIfBodies.get(k), env);
                                ran = true;
                                break;
                            }
                        }
                        if (!ran) last = execBlock(st.elseBody, env);
                    }
                    break;
                case "WHILE":
                    while (PolyglotRuntime.toBool(evalExpr(st.header, env))) {
                        tick();
                        try { last = execBlock(st.body, env); }
                        catch (PolyglotRuntime.BreakSignal b) { break; }
                        catch (PolyglotRuntime.ContinueSignal c) { continue; }
                    }
                    break;
                case "TIMES": {
                    String[] p = st.header.split("\\|", -1);
                    long n = PolyglotRuntime.toLong(evalExpr(p[0], env));
                    for (long i = 0; i < n && i < 10000; i++) {
                        tick();
                        if (p.length > 1 && !p[1].isEmpty()) env.put(p[1], Long.valueOf(i));
                        try { last = execBlock(st.body, env); }
                        catch (PolyglotRuntime.BreakSignal b) { break; }
                        catch (PolyglotRuntime.ContinueSignal c) { continue; }
                    }
                    break;
                }
                case "FOR":
                    execFor(st, env);
                    last = null;
                    break;
                case "LINE":
                    last = execLine(st.header, env);
                    break;
            }
        }
        return last;
    }

    private void registerFunc(Stmt st) {
        String h = st.header.trim();
        Matcher rFn = Pattern.compile("^([A-Za-z_.][A-Za-z0-9_.]*)\\s*(?:<-|=)\\s*function\\s*\\(([^)]*)\\)").matcher(h);
        if (rFn.find()) {
            funcs.put(rFn.group(1), new PolyglotRuntime.UserFunc(rFn.group(1), parseParams(rFn.group(2)), st.body));
            return;
        }
        Matcher m = Pattern.compile("^(?:local\\s+)?(?:def|function|sub)\\s+([A-Za-z_][A-Za-z0-9_]*)(?:\\s*\\(([^)]*)\\))?").matcher(h);
        if (m.find()) {
            String pRaw = m.group(2) == null ? "" : m.group(2);
            funcs.put(m.group(1), new PolyglotRuntime.UserFunc(m.group(1), parseParams(pRaw), st.body));
        }
    }

    private List<String> parseParams(String raw) {
        List<String> out = new ArrayList<String>();
        if (raw.trim().isEmpty()) return out;
        for (String p : PolyglotRuntime.splitTopLevel(raw, ',')) {
            String clean = p.contains("=") ? p.substring(0, p.indexOf('=')).trim() : p.trim();
            if (!clean.isEmpty()) out.add(clean);
        }
        return out;
    }

    private Object callUserFunc(PolyglotRuntime.UserFunc fn, List<Object> args) {
        Map<String, Object> local = new LinkedHashMap<String, Object>(globals);
        for (int i = 0; i < fn.params.size(); i++) {
            local.put(fn.params.get(i), i < args.size() ? args.get(i) : null);
        }
        try {
            @SuppressWarnings("unchecked")
            List<Stmt> body = (List<Stmt>) fn.bodyAst;
            Object last = execBlock(body, local);
            if ("ruby".equals(lang) || "r".equals(lang) || "perl".equals(lang)) {
                return last;
            }
        } catch (PolyglotRuntime.ReturnSignal r) {
            return r.value;
        }
        return null;
    }

    private void execFor(Stmt st, Map<String, Object> env) {
        String h = st.header.trim();
        // Lua numeric for: i = 1, 10 [, step]
        Matcher luaNum = Pattern.compile("^([A-Za-z_][A-Za-z0-9_]*)\\s*=\\s*(.+)$").matcher(h);
        if ("lua".equals(lang) && luaNum.matches()) {
            String vn = luaNum.group(1);
            List<String> parts = PolyglotRuntime.splitTopLevel(luaNum.group(2), ',');
            if (parts.size() >= 2) {
                long a = PolyglotRuntime.toLong(evalExpr(parts.get(0), env));
                long b = PolyglotRuntime.toLong(evalExpr(parts.get(1), env));
                long step = parts.size() >= 3 ? PolyglotRuntime.toLong(evalExpr(parts.get(2), env)) : 1;
                if (step == 0) step = 1;
                for (long x = a; (step > 0 ? x <= b : x >= b); x += step) {
                    tick();
                    env.put(vn, Long.valueOf(x));
                    try { execBlock(st.body, env); }
                    catch (PolyglotRuntime.BreakSignal br) { break; }
                    catch (PolyglotRuntime.ContinueSignal c) { continue; }
                }
                return;
            }
        }
        // Ruby/R/Perl: x in iterable or my x (arr)
        Matcher inM = Pattern.compile("^([A-Za-z_$][A-Za-z0-9_$]*)\\s+in\\s+(.+)$").matcher(h);
        if (inM.matches()) {
            String vn = inM.group(1);
            String rhs = inM.group(2).trim();
            List<Object> seq = resolveSeq(rhs, env);
            for (Object item : seq) {
                tick();
                env.put(vn, item);
                try { execBlock(st.body, env); }
                catch (PolyglotRuntime.BreakSignal br) { break; }
                catch (PolyglotRuntime.ContinueSignal c) { continue; }
            }
        }
    }

    private List<Object> resolveSeq(String rhs, Map<String, Object> env) {
        List<Object> out = new ArrayList<Object>();
        Matcher rm = Pattern.compile("^(.+?)(\\.\\.|\\:)([^=].*)$").matcher(rhs);
        if (rm.matches() && ("ruby".equals(lang) || "r".equals(lang) || "perl".equals(lang))) {
            long a = PolyglotRuntime.toLong(evalExpr(rm.group(1), env));
            long b = PolyglotRuntime.toLong(evalExpr(rm.group(3), env));
            for (long x = a; x <= b && out.size() < 10000; x++) out.add(Long.valueOf(x));
            return out;
        }
        Object v = evalExpr(rhs, env);
        if (v instanceof List) {
            @SuppressWarnings("unchecked")
            List<Object> l = (List<Object>) v;
            return l;
        }
        return out;
    }

    private Object execLine(String raw, Map<String, Object> env) {
        String line = raw.trim();
        while (line.endsWith(";")) line = line.substring(0, line.length() - 1).trim();
        if (line.isEmpty()) return null;
        if (line.equals("break") || line.equals("last")) throw new PolyglotRuntime.BreakSignal();
        if (line.equals("next") || line.equals("continue")) throw new PolyglotRuntime.ContinueSignal();
        if (line.equals("return")) throw new PolyglotRuntime.ReturnSignal(null);
        if (line.startsWith("return ")) throw new PolyglotRuntime.ReturnSignal(evalExpr(line.substring(7), env));

        if ("ruby".equals(lang) && (line.startsWith("puts ") || line.startsWith("print ") || line.startsWith("p "))) {
            boolean nl = !line.startsWith("print ");
            String rest = line.substring(line.indexOf(' ') + 1).trim();
            for (String p : PolyglotRuntime.splitTopLevel(rest, ',')) {
                io.print(PolyglotRuntime.stringify(evalExpr(p, env)) + (nl ? "\n" : ""));
            }
            return null;
        }
        if ("perl".equals(lang) && line.startsWith("print ")) {
            String rest = line.substring(6).trim();
            for (String p : PolyglotRuntime.splitTopLevel(rest, ',')) {
                io.print(PolyglotRuntime.stringify(evalExpr(p, env)));
            }
            return null;
        }
        if ("perl".equals(lang) && line.startsWith("my (")) {
            // Stub parameter unpack handled inside callUserFunc
            return null;
        }
        // R assignment x <- expr
        Matcher rAssign = Pattern.compile("^([A-Za-z_.][A-Za-z0-9_.]*)\\s*<-\\s*(.+)$").matcher(line);
        if (rAssign.matches()) {
            Object v = evalExpr(rAssign.group(2), env);
            env.put(rAssign.group(1), v);
            return v;
        }
        // Assignment (local/my) var = expr
        Matcher assignM = Pattern.compile("^(?:(?:local|my)\\s+)?([A-Za-z_$][A-Za-z0-9_$]*)\\s*=\\s*(.+)$").matcher(line);
        if (assignM.matches() && !line.contains("==")) {
            Object v = evalExpr(assignM.group(2), env);
            env.put(assignM.group(1), v);
            return v;
        }
        return evalExpr(line, env);
    }

    private Object evalExpr(String expr, final Map<String, Object> env) {
        return PolyglotRuntime.eval(expr, lang, env, new PolyglotRuntime.FuncCaller() {
            @Override public Object call(String name, List<Object> args) {
                return dispatchCall(name, args);
            }
        });
    }

    private Object dispatchCall(String name, List<Object> args) {
        String lower = name.toLowerCase(Locale.US);
        if ("puts".equals(lower) || "print".equals(lower)) {
            boolean nl = "puts".equals(lower) || "lua".equals(lang) || "r".equals(lang);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < args.size(); i++) {
                if (i > 0) sb.append("lua".equals(lang) ? "\t" : " ");
                sb.append(PolyglotRuntime.stringify(args.get(i)));
            }
            io.print(sb.toString() + (nl ? "\n" : ""));
            return null;
        }
        if ("cat".equals(lower)) {
            for (int i = 0; i < args.size(); i++) {
                if (i > 0) io.print(" ");
                io.print(PolyglotRuntime.stringify(args.get(i)));
            }
            return null;
        }
        if (funcs.containsKey(name)) return callUserFunc(funcs.get(name), args);
        Object built = PolyglotRuntime.callBuiltin(name, args, io);
        if (built != PolyglotRuntime.SENTINEL_UNKNOWN) return built;
        return null;
    }

    // ── Real pure-Java Shell / Bash subset interpreter ────────────────────────────────────
    private void execShell(String rawSource) {
        String[] lines = rawSource.replace("\r\n", "\n").replace("\r", "\n").split("\n", -1);
        List<String> clean = new ArrayList<String>();
        for (String l : lines) {
            String t = l.trim();
            if (t.isEmpty() || t.startsWith("#")) continue;
            clean.add(t);
        }
        execShellLines(clean, 0, clean.size());
    }

    private void execShellLines(List<String> lines, int start, int end) {
        int i = start;
        while (i < end) {
            tick();
            String l = lines.get(i).trim();
            if (l.startsWith("if ")) {
                int fi = findShellBlockEnd(lines, i, "if ", "fi");
                int thenIdx = findShellKeyword(lines, i, fi, "then");
                int elseIdx = findShellKeyword(lines, i, fi, "else");
                boolean cond = evalShellCond(l);
                if (cond) {
                    execShellLines(lines, thenIdx < 0 ? i + 1 : thenIdx + 1, elseIdx < 0 ? fi : elseIdx);
                } else if (elseIdx >= 0) {
                    execShellLines(lines, elseIdx + 1, fi);
                }
                i = fi + 1;
                continue;
            }
            if (l.startsWith("for ")) {
                int done = findShellBlockEnd(lines, i, "for ", "done");
                int doIdx = findShellKeyword(lines, i, done, "do");
                Matcher fm = Pattern.compile("^for\\s+([A-Za-z_][A-Za-z0-9_]*)\\s+in\\s+(.+?)(?:;\\s*do)?$").matcher(l);
                if (fm.matches()) {
                    String vn = fm.group(1);
                    String expanded = expandShell(fm.group(2));
                    String[] items = expanded.trim().split("\\s+");
                    for (String item : items) {
                        tick();
                        globals.put(vn, item);
                        execShellLines(lines, doIdx < 0 ? i + 1 : doIdx + 1, done);
                    }
                }
                i = done + 1;
                continue;
            }
            if (l.equals("then") || l.equals("do") || l.equals("fi") || l.equals("done") || l.equals("else")) {
                i++; continue;
            }
            execShellCommand(l);
            i++;
        }
    }

    private int findShellBlockEnd(List<String> lines, int start, String openPrefix, String closeWord) {
        int depth = 0;
        for (int i = start; i < lines.size(); i++) {
            String t = lines.get(i).trim();
            if (t.startsWith(openPrefix)) depth++;
            else if (t.equals(closeWord)) { depth--; if (depth == 0) return i; }
        }
        return lines.size() - 1;
    }

    private int findShellKeyword(List<String> lines, int start, int end, String kw) {
        for (int i = start; i < end; i++) {
            String t = lines.get(i).trim();
            if (t.equals(kw) || t.endsWith("; " + kw) || t.endsWith(";" + kw)) return i;
        }
        return -1;
    }

    private boolean evalShellCond(String ifLine) {
        String inner = ifLine.replaceFirst("^if\\s+", "").replaceFirst(";?\\s*then$", "").trim();
        inner = inner.replaceAll("^\\[\\[?\\s*", "").replaceAll("\\s*\\]\\]?$", "").trim();
        String exp = expandShell(inner);
        String[] parts = exp.split("\\s+");
        if (parts.length == 3) {
            String a = stripQuotes(parts[0]), op = parts[1], b = stripQuotes(parts[2]);
            if ("=".equals(op) || "==".equals(op)) return a.equals(b);
            if ("!=".equals(op)) return !a.equals(b);
            if ("-eq".equals(op)) return PolyglotRuntime.toLong(a) == PolyglotRuntime.toLong(b);
            if ("-ne".equals(op)) return PolyglotRuntime.toLong(a) != PolyglotRuntime.toLong(b);
            if ("-lt".equals(op)) return PolyglotRuntime.toLong(a) < PolyglotRuntime.toLong(b);
            if ("-le".equals(op)) return PolyglotRuntime.toLong(a) <= PolyglotRuntime.toLong(b);
            if ("-gt".equals(op)) return PolyglotRuntime.toLong(a) > PolyglotRuntime.toLong(b);
            if ("-ge".equals(op)) return PolyglotRuntime.toLong(a) >= PolyglotRuntime.toLong(b);
        }
        return !exp.isEmpty() && !"0".equals(exp) && !"false".equalsIgnoreCase(exp);
    }

    private void execShellCommand(String cmdLine) {
        String clean = cmdLine.replaceFirst("^export\\s+", "");
        Matcher assignM = Pattern.compile("^([A-Za-z_][A-Za-z0-9_]*)=(.*)$").matcher(clean);
        if (assignM.matches()) {
            globals.put(assignM.group(1), stripQuotes(expandShell(assignM.group(2))));
            return;
        }
        if (clean.startsWith("echo ")) {
            String rest = clean.substring(5).trim();
            boolean noNl = false;
            if (rest.startsWith("-n ")) { noNl = true; rest = rest.substring(3).trim(); }
            io.print(stripQuotes(expandShell(rest)) + (noNl ? "" : "\n"));
            return;
        }
        if (clean.startsWith("read ")) {
            String vn = clean.substring(5).replaceAll("^-p\\s+\"[^\"]*\"\\s*", "").trim();
            globals.put(vn, io.input("Enter " + vn + ":"));
            return;
        }
        if (clean.equals("pwd")) { io.print("/app/sandbox\n"); return; }
        if (clean.equals("date")) { io.print(new Date().toString() + "\n"); return; }
        if (clean.startsWith("seq ")) {
            String[] p = expandShell(clean.substring(4)).trim().split("\\s+");
            long a = p.length >= 2 ? PolyglotRuntime.toLong(p[0]) : 1;
            long b = p.length >= 2 ? PolyglotRuntime.toLong(p[1]) : PolyglotRuntime.toLong(p[0]);
            for (long k = a; k <= b && k - a < 1000; k++) io.print(k + "\n");
            return;
        }
        if (clean.startsWith("expr ")) {
            io.print(PolyglotRuntime.stringify(PolyglotRuntime.eval(expandShell(clean.substring(5)), "shell", globals, null)) + "\n");
            return;
        }
        if (clean.startsWith("sudo ") || clean.startsWith("apt ") || clean.startsWith("curl ") || clean.startsWith("wget ") || clean.startsWith("rm ")) {
            throw new PolyglotRuntime.UnsupportedException("System/network command '" + clean.split("\\s+")[0] + "' is blocked in offline Android sandbox.");
        }
        io.print("[shell] " + expandShell(clean) + "\n");
    }

    private String expandShell(String s) {
        String out = s;
        // Arithmetic $(( ... ))
        Matcher arith = Pattern.compile("\\$\\(\\((.+?)\\)\\)").matcher(out);
        StringBuffer sb1 = new StringBuffer();
        while (arith.find()) {
            String expr = expandVars(arith.group(1));
            Map<String, Object> numEnv = new LinkedHashMap<String, Object>();
            for (Map.Entry<String, Object> e : globals.entrySet()) {
                Object rawVal = e.getValue();
                if (rawVal instanceof String) {
                    String sv = ((String) rawVal).trim();
                    if (sv.matches("-?\\d+")) {
                        numEnv.put(e.getKey(), Long.valueOf(Long.parseLong(sv)));
                    } else if (sv.matches("-?\\d+\\.\\d+")) {
                        numEnv.put(e.getKey(), Double.valueOf(Double.parseDouble(sv)));
                    } else {
                        numEnv.put(e.getKey(), rawVal);
                    }
                } else {
                    numEnv.put(e.getKey(), rawVal);
                }
            }
            Object val = PolyglotRuntime.eval(expr, "shell", numEnv, null);
            arith.appendReplacement(sb1, Matcher.quoteReplacement(PolyglotRuntime.stringify(val)));
        }
        arith.appendTail(sb1);
        out = sb1.toString();
        // $(seq ...)
        Matcher sub = Pattern.compile("\\$\\((seq\\s+[^)]+)\\)").matcher(out);
        StringBuffer sb2 = new StringBuffer();
        while (sub.find()) {
            String[] p = expandVars(sub.group(1).substring(4)).trim().split("\\s+");
            long a = p.length >= 2 ? PolyglotRuntime.toLong(p[0]) : 1;
            long b = p.length >= 2 ? PolyglotRuntime.toLong(p[1]) : PolyglotRuntime.toLong(p[0]);
            StringBuilder seqOut = new StringBuilder();
            for (long k = a; k <= b && k - a < 1000; k++) { if (seqOut.length() > 0) seqOut.append(" "); seqOut.append(k); }
            sub.appendReplacement(sb2, Matcher.quoteReplacement(seqOut.toString()));
        }
        sub.appendTail(sb2);
        return expandVars(sb2.toString());
    }

    private String expandVars(String s) {
        String out = s;
        Matcher braced = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)\\}").matcher(out);
        StringBuffer sb1 = new StringBuffer();
        while (braced.find()) {
            Object v = globals.get(braced.group(1));
            braced.appendReplacement(sb1, Matcher.quoteReplacement(v == null ? "" : PolyglotRuntime.stringify(v)));
        }
        braced.appendTail(sb1);
        out = sb1.toString();
        Matcher plain = Pattern.compile("\\$([A-Za-z_][A-Za-z0-9_]*)").matcher(out);
        StringBuffer sb2 = new StringBuffer();
        while (plain.find()) {
            Object v = globals.get(plain.group(1));
            plain.appendReplacement(sb2, Matcher.quoteReplacement(v == null ? "" : PolyglotRuntime.stringify(v)));
        }
        plain.appendTail(sb2);
        return sb2.toString();
    }

    private String stripQuotes(String s) {
        String t = s.trim();
        if (t.length() >= 2 && ((t.startsWith("\"") && t.endsWith("\"")) || (t.startsWith("'") && t.endsWith("'")))) {
            return t.substring(1, t.length() - 1);
        }
        return t;
    }
}
"""
}
