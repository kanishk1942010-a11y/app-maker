package com.example.engine.universal

/**
 * Pure-Java (ECJ -1.8) interpreter engine for brace-based Top-20 languages:
 * C, C++, C#, Go, Rust, Dart, Swift, and PHP (including HTML+PHP template mixing).
 */
object CLikeRuntimeSources {

    fun cLikeEngineJava(pkg: String): String = """package $pkg;

import java.util.*;
import java.util.regex.*;

public class CLikeEngine {
    private final String lang;
    private final PolyglotRuntime.IO io;
    private final Map<String, Object> globals = new LinkedHashMap<String, Object>();
    private final Map<String, PolyglotRuntime.UserFunc> funcs = new LinkedHashMap<String, PolyglotRuntime.UserFunc>();
    private int steps = 0;

    private static class Stmt {
        final String kind; // LINE, IF, FOR, WHILE, LOOP, FUNC, SWITCH
        final String header;
        final List<Stmt> body = new ArrayList<Stmt>();
        final List<String> elseIfConds = new ArrayList<String>();
        final List<List<Stmt>> elseIfBodies = new ArrayList<List<Stmt>>();
        final List<Stmt> elseBody = new ArrayList<Stmt>();
        Stmt(String k, String h) { kind = k; header = h; }
    }

    public CLikeEngine(String lang, PolyglotRuntime.IO io) {
        this.lang = lang.toLowerCase(Locale.US);
        this.io = io;
    }

    public void exec(String rawSource) {
        if ("php".equals(lang)) {
            execPhpTemplate(rawSource);
            return;
        }
        checkUnsupportedImports(rawSource);
        String cleaned = stripComments(rawSource);
        List<Stmt> stmts = parseBlock(cleaned, 0, cleaned.length());
        execBlock(stmts, globals);
        if (funcs.containsKey("main")) {
            callUserFunc(funcs.get("main"), Collections.<Object>emptyList());
        } else if (funcs.containsKey("Main")) {
            callUserFunc(funcs.get("Main"), Collections.<Object>emptyList());
        }
    }

    private void execPhpTemplate(String raw) {
        if (!raw.contains("<?")) {
            String cleaned = stripComments(raw);
            execBlock(parseBlock(cleaned, 0, cleaned.length()), globals);
            return;
        }
        int pos = 0;
        while (pos < raw.length()) {
            int open = raw.indexOf("<?", pos);
            if (open < 0) {
                io.print(raw.substring(pos));
                break;
            }
            if (open > pos) io.print(raw.substring(pos, open));
            int codeStart = open + 2;
            if (raw.regionMatches(true, codeStart, "php", 0, 3)) codeStart += 3;
            int close = raw.indexOf("?>", codeStart);
            String phpCode = close < 0 ? raw.substring(codeStart) : raw.substring(codeStart, close);
            checkUnsupportedImports(phpCode);
            String cleaned = stripComments(phpCode);
            execBlock(parseBlock(cleaned, 0, cleaned.length()), globals);
            if (close < 0) break;
            pos = close + 2;
        }
    }

    private void checkUnsupportedImports(String src) {
        String lower = src.toLowerCase(Locale.US);
        if (("c".equals(lang) || "cpp".equals(lang)) &&
                (lower.contains("pthread.h") || lower.contains("sys/socket.h") || lower.contains("windows.h") || lower.contains("jni.h"))) {
            throw new PolyglotRuntime.UnsupportedException("Native OS/NDK header is not supported by on-device C/C++ subset engine (Clang/NDK not bundled).");
        }
        if ("go".equals(lang) && (lower.contains("\"net/http\"") || lower.contains("\"os/exec\""))) {
            throw new PolyglotRuntime.UnsupportedException("Go package requires full Go runtime (not bundled offline). Pure Go logic/fmt/math IS supported.");
        }
        if ("rust".equals(lang) && (lower.contains("use tokio") || lower.contains("use actix") || lower.contains("use reqwest"))) {
            throw new PolyglotRuntime.UnsupportedException("External Rust crate requires Cargo/rustc (not bundled offline). Core Rust syntax IS supported.");
        }
        if ("dart".equals(lang) && lower.contains("package:flutter/")) {
            io.print("[NOTE] Flutter widget SDK is not bundled inside this offline APK. Running Dart logic only.\n");
        }
        if ("php".equals(lang) && (lower.contains("mysqli_connect") || lower.contains("curl_init") || lower.contains("new pdo("))) {
            throw new PolyglotRuntime.UnsupportedException("PHP network/MySQL extension requires a live PHP server (not bundled offline). Core PHP & HTML rendering IS supported.");
        }
    }

    private String stripComments(String src) {
        StringBuilder sb = new StringBuilder();
        boolean inS = false, inD = false;
        for (int i = 0; i < src.length(); i++) {
            char c = src.charAt(i);
            if (c == '\\' && (inS || inD)) {
                sb.append(c);
                if (i + 1 < src.length()) sb.append(src.charAt(++i));
                continue;
            }
            if (c == '\'' && !inD) { inS = !inS; sb.append(c); continue; }
            if (c == '"' && !inS) { inD = !inD; sb.append(c); continue; }
            if (!inS && !inD) {
                if (c == '/' && i + 1 < src.length() && src.charAt(i + 1) == '/') {
                    while (i < src.length() && src.charAt(i) != '\n') i++;
                    sb.append('\n');
                    continue;
                }
                if (c == '/' && i + 1 < src.length() && src.charAt(i + 1) == '*') {
                    int end = src.indexOf("*/", i + 2);
                    i = end < 0 ? src.length() : end + 1;
                    continue;
                }
                if (("c".equals(lang) || "cpp".equals(lang)) && c == '#') {
                    while (i < src.length() && src.charAt(i) != '\n') i++;
                    continue;
                }
            }
            sb.append(c);
        }
        return sb.toString();
    }

    private List<Stmt> parseBlock(String s, int start, int end) {
        List<Stmt> out = new ArrayList<Stmt>();
        int i = start;
        while (i < end) {
            while (i < end && (Character.isWhitespace(s.charAt(i)) || s.charAt(i) == ';')) i++;
            if (i >= end) break;
            int headerStart = i;
            boolean inS = false, inD = false;
            int pDepth = 0;
            while (i < end) {
                char c = s.charAt(i);
                if (c == '\\' && (inS || inD)) { i += 2; continue; }
                if (c == '\'' && !inD) inS = !inS;
                else if (c == '"' && !inS) inD = !inD;
                else if (!inS && !inD) {
                    if (c == '(') pDepth++;
                    else if (c == ')') pDepth = Math.max(0, pDepth - 1);
                    else if (pDepth == 0 && (c == ';' || c == '{' || c == '\n')) {
                        String soFar = s.substring(headerStart, i).trim();
                        if (c == '\n' && !isBlockOrStmtBoundary(soFar, s, i + 1, end)) {
                            i++; continue;
                        }
                        break;
                    }
                }
                i++;
            }
            String header = s.substring(headerStart, Math.min(i, end)).trim();
            char term = i < end ? s.charAt(i) : ';';
            if (header.isEmpty()) { i++; continue; }

            if (term == '{') {
                int close = PolyglotRuntime.findMatching(s, i, '{', '}');
                if (close < 0) close = end;
                String hl = header.trim();
                // Skip Go/Rust/C# namespace/package/class wrappers by flattening inner body
                if (hl.startsWith("namespace ") || hl.startsWith("public class ") || hl.startsWith("class ") ||
                        hl.startsWith("internal class ") || hl.startsWith("object ") || hl.startsWith("struct ")) {
                    out.addAll(parseBlock(s, i + 1, close));
                    i = close + 1;
                    continue;
                }
                if (hl.startsWith("if ") || hl.startsWith("if(") || hl.equals("if")) {
                    Stmt st = new Stmt("IF", extractCond(hl, "if"));
                    st.body.addAll(parseBlock(s, i + 1, close));
                    i = close + 1;
                    i = parseElseChain(s, i, end, st);
                    out.add(st);
                } else if (hl.startsWith("for ") || hl.startsWith("for(") || hl.startsWith("foreach ") || hl.startsWith("foreach(")) {
                    Stmt st = new Stmt("FOR", extractForHeader(hl));
                    st.body.addAll(parseBlock(s, i + 1, close));
                    out.add(st);
                    i = close + 1;
                } else if (hl.startsWith("while ") || hl.startsWith("while(")) {
                    Stmt st = new Stmt("WHILE", extractCond(hl, "while"));
                    st.body.addAll(parseBlock(s, i + 1, close));
                    out.add(st);
                    i = close + 1;
                } else if (hl.equals("loop")) {
                    Stmt st = new Stmt("LOOP", "true");
                    st.body.addAll(parseBlock(s, i + 1, close));
                    out.add(st);
                    i = close + 1;
                } else if (isFuncHeader(hl)) {
                    Stmt st = new Stmt("FUNC", hl);
                    st.body.addAll(parseBlock(s, i + 1, close));
                    out.add(st);
                    i = close + 1;
                } else {
                    out.addAll(parseBlock(s, i + 1, close));
                    i = close + 1;
                }
            } else {
                // Single-line if / for / while without braces
                i++;
                if (header.startsWith("import ") || header.startsWith("package ") ||
                        header.startsWith("using ") || header.startsWith("include ") ||
                        header.startsWith("require ") || header.equals("using namespace std")) {
                    continue;
                }
                if ((header.startsWith("if ") || header.startsWith("if(")) && hasInlineBody(header)) {
                    int split = findParenEnd(header, "if");
                    if (split > 0 && split < header.length() - 1) {
                        Stmt st = new Stmt("IF", header.substring(header.indexOf('(') + 1, split).trim());
                        st.body.add(new Stmt("LINE", header.substring(split + 1).trim()));
                        out.add(st);
                        continue;
                    }
                }
                out.add(new Stmt("LINE", header));
            }
        }
        return out;
    }

    private boolean isBlockOrStmtBoundary(String soFar, String full, int nextPos, int end) {
        if ("go".equals(lang) || "rust".equals(lang) || "swift".equals(lang)) {
            while (nextPos < end && Character.isWhitespace(full.charAt(nextPos))) nextPos++;
            if (nextPos < end && full.charAt(nextPos) == '{') return false;
            if (soFar.endsWith(",") || soFar.endsWith("+") || soFar.endsWith("(")) return false;
            return true;
        }
        return false;
    }

    private int parseElseChain(String s, int i, int end, Stmt ifStmt) {
        while (true) {
            int save = i;
            while (i < end && Character.isWhitespace(s.charAt(i))) i++;
            if (s.startsWith("else if", i) || s.startsWith("elseif", i)) {
                int brace = s.indexOf('{', i);
                if (brace < 0 || brace >= end) break;
                String eh = s.substring(i, brace).trim();
                int close = PolyglotRuntime.findMatching(s, brace, '{', '}');
                if (close < 0) close = end;
                String kw = eh.startsWith("elseif") ? "elseif" : "else if";
                ifStmt.elseIfConds.add(extractCond(eh, kw));
                ifStmt.elseIfBodies.add(parseBlock(s, brace + 1, close));
                i = close + 1;
            } else if (s.startsWith("else", i) && i + 4 <= end &&
                    (i + 4 == end || !PolyglotRuntime.isIdentPart(s.charAt(i + 4)))) {
                int brace = s.indexOf('{', i + 4);
                if (brace < 0 || brace >= end) break;
                int close = PolyglotRuntime.findMatching(s, brace, '{', '}');
                if (close < 0) close = end;
                ifStmt.elseBody.addAll(parseBlock(s, brace + 1, close));
                i = close + 1;
                break;
            } else {
                i = save;
                break;
            }
        }
        return i;
    }

    private boolean isFuncHeader(String hl) {
        if (!hl.contains("(") || !hl.contains(")")) return false;
        if (hl.startsWith("func ") || hl.startsWith("fn ") || hl.startsWith("function ")) return true;
        if (hl.startsWith("if") || hl.startsWith("for") || hl.startsWith("while") || hl.startsWith("switch") || hl.startsWith("foreach")) return false;
        return hl.matches(".*\\b[A-Za-z_][A-Za-z0-9_]*\\s*\\([^)]*\\).*");
    }

    private String extractCond(String hl, String kw) {
        String rest = hl.substring(kw.length()).trim();
        if (rest.startsWith("(") && rest.endsWith(")")) {
            rest = rest.substring(1, rest.length() - 1).trim();
        }
        return rest;
    }

    private String extractForHeader(String hl) {
        String rest = hl.startsWith("foreach") ? hl.substring(7).trim() : hl.substring(3).trim();
        if (rest.startsWith("(") && rest.endsWith(")")) {
            rest = rest.substring(1, rest.length() - 1).trim();
        }
        return rest;
    }

    private boolean hasInlineBody(String h) {
        int end = findParenEnd(h, "if");
        return end > 0 && end + 1 < h.length() && !h.substring(end + 1).trim().isEmpty();
    }

    private int findParenEnd(String h, String kw) {
        int open = h.indexOf('(', kw.length());
        return open < 0 ? -1 : PolyglotRuntime.findMatching(h, open, '(', ')');
    }

    private void tick() {
        if (++steps > PolyglotRuntime.MAX_STEPS) {
            throw new RuntimeException("Execution stopped: step limit (" + PolyglotRuntime.MAX_STEPS + ") reached (possible infinite loop).");
        }
    }

    private void execBlock(List<Stmt> stmts, Map<String, Object> env) {
        for (Stmt st : stmts) {
            tick();
            switch (st.kind) {
                case "FUNC":
                    registerFunc(st);
                    break;
                case "IF":
                    if (PolyglotRuntime.toBool(evalExpr(st.header, env))) {
                        execBlock(st.body, env);
                    } else {
                        boolean ran = false;
                        for (int k = 0; k < st.elseIfConds.size(); k++) {
                            if (PolyglotRuntime.toBool(evalExpr(st.elseIfConds.get(k), env))) {
                                execBlock(st.elseIfBodies.get(k), env);
                                ran = true;
                                break;
                            }
                        }
                        if (!ran) execBlock(st.elseBody, env);
                    }
                    break;
                case "WHILE":
                case "LOOP":
                    while ("LOOP".equals(st.kind) || PolyglotRuntime.toBool(evalExpr(st.header, env))) {
                        tick();
                        try { execBlock(st.body, env); }
                        catch (PolyglotRuntime.BreakSignal b) { break; }
                        catch (PolyglotRuntime.ContinueSignal c) { continue; }
                    }
                    break;
                case "FOR":
                    execFor(st, env);
                    break;
                case "LINE":
                    execLine(st.header, env);
                    break;
            }
        }
    }

    private void registerFunc(Stmt st) {
        int open = st.header.indexOf('(');
        int close = PolyglotRuntime.findMatching(st.header, open, '(', ')');
        if (open < 0 || close < 0) return;
        String before = st.header.substring(0, open).trim();
        String[] parts = before.split("\\s+");
        String name = parts[parts.length - 1];
        String pRaw = st.header.substring(open + 1, close).trim();
        List<String> params = new ArrayList<String>();
        if (!pRaw.isEmpty()) {
            for (String p : PolyglotRuntime.splitTopLevel(pRaw, ',')) {
                String clean = p.trim();
                if (clean.isEmpty()) continue;
                if (clean.contains(":")) {
                    // Rust / Dart / Swift / TypeScript style: name: Type
                    clean = clean.substring(0, clean.indexOf(':')).trim();
                }
                String[] tk = clean.split("\\s+");
                String pn;
                if ("go".equals(lang) && tk.length >= 2) {
                    // Go style: n int (name comes FIRST, type comes SECOND)
                    pn = tk[0];
                } else {
                    pn = tk[tk.length - 1];
                }
                pn = pn.replace("*", "").replace("&", "").replace("mut ", "").trim();
                if ("_".equals(pn) && tk.length >= 2) pn = tk[tk.length - 1];
                if (!pn.isEmpty()) params.add(pn);
            }
        }
        funcs.put(name, new PolyglotRuntime.UserFunc(name, params, st.body));
    }

    private Object callUserFunc(PolyglotRuntime.UserFunc fn, List<Object> args) {
        Map<String, Object> local = new LinkedHashMap<String, Object>(globals);
        for (int i = 0; i < fn.params.size(); i++) {
            local.put(fn.params.get(i), i < args.size() ? args.get(i) : null);
        }
        try {
            @SuppressWarnings("unchecked")
            List<Stmt> body = (List<Stmt>) fn.bodyAst;
            execBlock(body, local);
        } catch (PolyglotRuntime.ReturnSignal r) {
            return r.value;
        }
        return null;
    }

    private void execFor(Stmt st, Map<String, Object> env) {
        String h = st.header.trim();
        // Rust / Swift / Dart / C# / Go range-style: "i in 1..5", "i in 1...5", "var x in arr", "i, v := range arr"
        Matcher inM = Pattern.compile("^(?:var|val|let|final|int|auto|String|string)?\\s*([A-Za-z_$][A-Za-z0-9_$]*)\\s+in\\s+(.+)$").matcher(h);
        if (inM.matches()) {
            String vn = inM.group(1);
            String rhs = inM.group(2).trim();
            List<Object> seq = resolveIterable(rhs, env);
            for (Object item : seq) {
                tick();
                env.put(vn, item);
                try { execBlock(st.body, env); }
                catch (PolyglotRuntime.BreakSignal b) { break; }
                catch (PolyglotRuntime.ContinueSignal c) { continue; }
            }
            return;
        }
        // Go range: "_, v := range arr" or "i, v := range arr"
        Matcher goRange = Pattern.compile("^([A-Za-z_][A-Za-z0-9_]*)\\s*,\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*:?=\\s*range\\s+(.+)$").matcher(h);
        if (goRange.matches()) {
            String kVar = goRange.group(1), vVar = goRange.group(2);
            List<Object> seq = resolveIterable(goRange.group(3), env);
            for (int idx = 0; idx < seq.size(); idx++) {
                tick();
                if (!"_".equals(kVar)) env.put(kVar, Long.valueOf(idx));
                if (!"_".equals(vVar)) env.put(vVar, seq.get(idx));
                try { execBlock(st.body, env); }
                catch (PolyglotRuntime.BreakSignal b) { break; }
                catch (PolyglotRuntime.ContinueSignal c) { continue; }
            }
            return;
        }
        // PHP foreach (arr as v)
        Matcher phpFe = Pattern.compile("^(.+?)\\s+as\\s+(\\$[A-Za-z_][A-Za-z0-9_]*)$").matcher(h);
        if (phpFe.matches()) {
            List<Object> seq = resolveIterable(phpFe.group(1), env);
            String vn = phpFe.group(2);
            for (Object item : seq) {
                tick();
                env.put(vn, item);
                try { execBlock(st.body, env); }
                catch (PolyglotRuntime.BreakSignal b) { break; }
                catch (PolyglotRuntime.ContinueSignal c) { continue; }
            }
            return;
        }
        // C-style: init; cond; step
        String[] parts = h.split(";", 3);
        if (parts.length == 3) {
            if (!parts[0].trim().isEmpty()) execLine(parts[0].trim(), env);
            while (parts[1].trim().isEmpty() || PolyglotRuntime.toBool(evalExpr(parts[1].trim(), env))) {
                tick();
                try { execBlock(st.body, env); }
                catch (PolyglotRuntime.BreakSignal b) { break; }
                catch (PolyglotRuntime.ContinueSignal c) { /* run step */ }
                if (!parts[2].trim().isEmpty()) execLine(parts[2].trim(), env);
            }
            return;
        }
        // Go while-style "for cond { ... }"
        while (h.isEmpty() || PolyglotRuntime.toBool(evalExpr(h, env))) {
            tick();
            try { execBlock(st.body, env); }
            catch (PolyglotRuntime.BreakSignal b) { break; }
            catch (PolyglotRuntime.ContinueSignal c) { continue; }
        }
    }

    private List<Object> resolveIterable(String rhs, Map<String, Object> env) {
        List<Object> out = new ArrayList<Object>();
        String t = rhs.trim();
        Matcher rm = Pattern.compile("^(.+?)(\\.\\.\\.|\\.\\.<|\\.\\.=|\\.\\.)(.+)$").matcher(t);
        if (rm.matches()) {
            long a = PolyglotRuntime.toLong(evalExpr(rm.group(1), env));
            String op = rm.group(2);
            long b = PolyglotRuntime.toLong(evalExpr(rm.group(3), env));
            long end = ("...".equals(op) || "..=".equals(op)) ? b + 1 : b;
            for (long x = a; x < end && out.size() < 10000; x++) out.add(Long.valueOf(x));
            return out;
        }
        Object v = evalExpr(t, env);
        if (v instanceof List) {
            @SuppressWarnings("unchecked")
            List<Object> l = (List<Object>) v;
            return l;
        }
        return out;
    }

    private void execLine(String lineRaw, Map<String, Object> env) {
        String line = lineRaw.trim();
        while (line.endsWith(";")) line = line.substring(0, line.length() - 1).trim();
        if (line.isEmpty() || line.equals("break")) {
            if (line.equals("break")) throw new PolyglotRuntime.BreakSignal();
            return;
        }
        if (line.equals("continue")) throw new PolyglotRuntime.ContinueSignal();
        if (line.equals("return")) throw new PolyglotRuntime.ReturnSignal(null);
        if (line.startsWith("return ")) {
            throw new PolyglotRuntime.ReturnSignal(evalExpr(line.substring(7), env));
        }
        // C++ cout << a << b << endl
        if ("cpp".equals(lang) && (line.startsWith("cout") || line.startsWith("std::cout")) && line.contains("<<")) {
            String[] parts = line.split("<<");
            StringBuilder sb = new StringBuilder();
            for (int i = 1; i < parts.length; i++) {
                String p = parts[i].trim();
                if (p.equals("endl") || p.equals("std::endl")) sb.append("\n");
                else sb.append(PolyglotRuntime.stringify(evalExpr(p, env)));
            }
            io.print(sb.toString());
            return;
        }
        // C++ cin >> x
        if ("cpp".equals(lang) && (line.startsWith("cin") || line.startsWith("std::cin")) && line.contains(">>")) {
            String vn = line.substring(line.indexOf(">>") + 2).trim();
            String ans = io.input("Input for " + vn + ":");
            env.put(vn, parseSmartInput(ans));
            return;
        }
        // PHP echo / print
        if ("php".equals(lang) && (line.startsWith("echo ") || line.startsWith("print "))) {
            String rest = line.startsWith("echo ") ? line.substring(5) : line.substring(6);
            for (String p : PolyglotRuntime.splitTopLevel(rest, ',')) {
                io.print(PolyglotRuntime.stringify(evalExpr(p, env)));
            }
            return;
        }
        // Increment / decrement x++ / ++x / x--
        Matcher incM = Pattern.compile("^([A-Za-z_$][A-Za-z0-9_$]*)\\s*(\\+\\+|--)$").matcher(line);
        if (incM.matches()) {
            String vn = incM.group(1);
            double delta = "++".equals(incM.group(2)) ? 1 : -1;
            env.put(vn, PolyglotRuntime.num(PolyglotRuntime.toDouble(env.get(vn)) + delta));
            return;
        }
        Matcher preInc = Pattern.compile("^(\\+\\+|--)\\s*([A-Za-z_$][A-Za-z0-9_$]*)$").matcher(line);
        if (preInc.matches()) {
            String vn = preInc.group(2);
            double delta = "++".equals(preInc.group(1)) ? 1 : -1;
            env.put(vn, PolyglotRuntime.num(PolyglotRuntime.toDouble(env.get(vn)) + delta));
            return;
        }
        // Compound assignment += -= *= /=
        Matcher compM = Pattern.compile("^([A-Za-z_$][A-Za-z0-9_$]*)\\s*([+\\-*/])=\\s*(.+)$").matcher(line);
        if (compM.matches()) {
            String vn = compM.group(1);
            String op = compM.group(2);
            Object rhs = evalExpr(compM.group(3), env);
            Object cur = env.get(vn);
            if ("+".equals(op) && (cur instanceof String || rhs instanceof String)) {
                env.put(vn, PolyglotRuntime.stringify(cur) + PolyglotRuntime.stringify(rhs));
            } else {
                double a = PolyglotRuntime.toDouble(cur), b = PolyglotRuntime.toDouble(rhs);
                double r = "+".equals(op) ? a + b : "-".equals(op) ? a - b : "*".equals(op) ? a * b : (b == 0 ? 0 : a / b);
                env.put(vn, PolyglotRuntime.num(r));
            }
            return;
        }
        // Declaration / assignment (supports Go :=, var/let/const/final/int/double/string/auto/bool/mut)
        Matcher assignM = Pattern.compile("^(?:(?:const|final|var|let|auto|mut|int|long|float|double|char|bool|boolean|String|string|i32|i64|f64|f32|usize|std::string)\\s+)*([A-Za-z_$][A-Za-z0-9_$]*)(?:\\s*:\\s*[^=]+)?\\s*(:?=)\\s*(.+)$").matcher(line);
        if (assignM.matches() && !line.contains("==")) {
            String vn = assignM.group(1);
            Object val = evalExpr(assignM.group(3), env);
            env.put(vn, val);
            return;
        }
        // Standalone uninitialized declaration e.g. int x;
        Matcher declOnly = Pattern.compile("^(?:var|let|int|long|float|double|char|bool|String|string|std::string)\\s+([A-Za-z_$][A-Za-z0-9_$]*)(?:\\s*:\\s*\\S+)?$").matcher(line);
        if (declOnly.matches()) {
            env.put(declOnly.group(1), Long.valueOf(0L));
            return;
        }
        // Expression statement (function calls like printf, println!, fmt.Println, Console.WriteLine, etc.)
        evalExpr(line, env);
    }

    private Object parseSmartInput(String raw) {
        if (raw == null) return "";
        try { return Long.valueOf(Long.parseLong(raw.trim())); } catch (Exception ignored) {}
        try { return Double.valueOf(Double.parseDouble(raw.trim())); } catch (Exception ignored) {}
        return raw;
    }

    private Object evalExpr(String expr, final Map<String, Object> env) {
        if (expr == null) return null;
        String clean = expr.trim();
        // Handle Go slice literal []int{1,2,3}
        clean = clean.replaceAll("\\[\\]\\s*[A-Za-z0-9_]+\\s*\\{", "{");
        // Handle Rust println!("fmt {}", a) by letting caller dispatch
        return PolyglotRuntime.eval(clean, lang, env, new PolyglotRuntime.FuncCaller() {
            @Override public Object call(String name, List<Object> args) {
                return dispatchCall(name, args, env);
            }
        });
    }

    private Object dispatchCall(String name, List<Object> args, Map<String, Object> env) {
        String lower = name.toLowerCase(Locale.US);
        if ("printf".equals(lower) || "fmt.printf".equals(lower)) {
            if (!args.isEmpty()) {
                io.print(PolyglotRuntime.formatPrintf(PolyglotRuntime.stringify(args.get(0)), args.subList(1, args.size())));
            }
            return null;
        }
        if ("fmt.sprintf".equals(lower) || "sprintf".equals(lower)) {
            if (args.isEmpty()) return "";
            return PolyglotRuntime.formatPrintf(PolyglotRuntime.stringify(args.get(0)), args.subList(1, args.size()));
        }
        if ("println!".equals(lower) || "print!".equals(lower) || "format!".equals(lower)) {
            String out = formatRustMacro(args);
            if ("format!".equals(lower)) return out;
            io.print(out + ("println!".equals(lower) ? "\n" : ""));
            return null;
        }
        if ("fmt.println".equals(lower) || "console.writeline".equals(lower) || "print".equals(lower) || "println".equals(lower)) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < args.size(); i++) {
                if (i > 0) sb.append(" ");
                sb.append(PolyglotRuntime.stringify(args.get(i)));
            }
            io.print(sb.toString() + "\n");
            return null;
        }
        if ("fmt.print".equals(lower) || "console.write".equals(lower)) {
            for (Object a : args) io.print(PolyglotRuntime.stringify(a));
            return null;
        }
        if ("scanf".equals(lower) || "fmt.scanln".equals(lower) || "fmt.scan".equals(lower)) {
            return parseSmartInput(io.input("Enter input:"));
        }
        if ("console.readline".equals(lower) || "stdin.readlinesync".equals(lower)) {
            return io.input("Enter input:");
        }
        if (funcs.containsKey(name)) return callUserFunc(funcs.get(name), args);
        Object built = PolyglotRuntime.callBuiltin(name, args, io);
        if (built != PolyglotRuntime.SENTINEL_UNKNOWN) return built;
        return null;
    }

    private String formatRustMacro(List<Object> args) {
        if (args.isEmpty()) return "";
        String fmt = PolyglotRuntime.stringify(args.get(0));
        int ai = 1;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < fmt.length(); i++) {
            if (fmt.charAt(i) == '{') {
                int end = fmt.indexOf('}', i + 1);
                if (end > i) {
                    sb.append(ai < args.size() ? PolyglotRuntime.stringify(args.get(ai++)) : "");
                    i = end;
                    continue;
                }
            }
            sb.append(fmt.charAt(i));
        }
        return sb.toString();
    }
}
"""
}
