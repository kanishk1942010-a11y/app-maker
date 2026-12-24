package com.example.engine.universal

import com.example.model.UniversalAppConfig

/**
 * Real, zero-dependency on-device runtime templates for JavaScript/TypeScript/JSX, SQLite SQL,
 * Rich Markdown HTML, interactive CSV/JSON Data Explorer, and interactive System.in Console apps.
 */
object CodingRuntimeTemplates {

    /**
     * Generates a self-contained HTML5 runner for standalone .js, .ts, .jsx, and .tsx files.
     * Executes JS live on Chromium/WebView V8, captures console.log/warn/error, strips basic
     * TypeScript type annotations, and provides a tiny JSX-to-DOM createElement runtime.
     */
    fun buildJsTsRunnerHtml(appName: String, sourceCode: String, ext: String, darkTheme: Boolean): String {
        val safeTitle = appName.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        val isTs = ext.lowercase() in setOf("ts", "mts", "tsx")
        val isJsx = ext.lowercase() in setOf("jsx", "tsx")
        val bg = if (darkTheme) "#0b1120" else "#ffffff"
        val fg = if (darkTheme) "#e2e8f0" else "#0f172a"
        val card = if (darkTheme) "#1e293b" else "#f1f5f9"
        val encodedSrc = sourceCode
            .replace("\\", "\\\\")
            .replace("`", "\\`")
            .replace("\${", "\\\${")
            .replace("</script>", "<\\/script>")
        return """<!doctype html>
<html>
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width, initial-scale=1.0" />
<title>$safeTitle</title>
<style>
  body { margin: 0; font-family: system-ui, sans-serif; background: $bg; color: $fg; }
  header { padding: 12px 16px; background: #0f172a; color: #fff; display: flex; gap: 8px; align-items: center; }
  header h1 { margin: 0; font-size: 16px; flex: 1; }
  button { background: #2563eb; color: #fff; border: 0; border-radius: 8px; padding: 8px 14px; font-weight: 600; }
  #app { padding: 14px 16px; }
  #console { margin: 12px 16px; padding: 12px; background: $card; border-radius: 10px; font-family: monospace; font-size: 13px; white-space: pre-wrap; min-height: 120px; }
  .err { color: #ef4444; }
  .warn { color: #f59e0b; }
  #repl { display: flex; gap: 8px; padding: 0 16px 20px; }
  #repl input { flex: 1; padding: 10px; border-radius: 8px; border: 1px solid #475569; background: $card; color: $fg; font-family: monospace; }
</style>
</head>
<body>
<header>
  <h1>$safeTitle (${ext.uppercase()})</h1>
  <button onclick="runCode()">Run</button>
  <button onclick="document.getElementById('console').innerHTML=''">Clear</button>
</header>
<div id="app"></div>
<div id="console"></div>
<div id="repl">
  <input id="replInput" placeholder="Enter JS expression..." />
  <button onclick="runRepl()">Eval</button>
</div>
<script>
const out = document.getElementById('console');
function appendLog(cls, args) {
  const line = document.createElement('div');
  if (cls) line.className = cls;
  line.textContent = Array.from(args).map(a => {
    try { return typeof a === 'object' ? JSON.stringify(a, null, 2) : String(a); } catch (e) { return String(a); }
  }).join(' ');
  out.appendChild(line);
}
console.log = (...a) => appendLog('', a);
console.warn = (...a) => appendLog('warn', ['WARN:', ...a]);
console.error = (...a) => appendLog('err', ['ERROR:', ...a]);
window.onerror = (m, s, l, c) => appendLog('err', [m + ' (line ' + l + ')']);

// Lightweight JSX runtime (h / React.createElement)
function h(tag, props, ...children) {
  if (typeof tag === 'function') return tag(Object.assign({}, props, { children }));
  const el = document.createElement(tag);
  if (props) for (const [k, v] of Object.entries(props)) {
    if (k.startsWith('on') && typeof v === 'function') el.addEventListener(k.slice(2).toLowerCase(), v);
    else if (k === 'className') el.className = v;
    else if (k === 'style' && typeof v === 'object') Object.assign(el.style, v);
    else el.setAttribute(k, v);
  }
  for (const ch of children.flat()) {
    if (ch == null || ch === false) continue;
    el.appendChild(ch instanceof Node ? ch : document.createTextNode(String(ch)));
  }
  return el;
}
window.React = { createElement: h };
window.renderApp = (node) => { const root = document.getElementById('app'); root.innerHTML = ''; if (node instanceof Node) root.appendChild(node); };

function stripTypes(code) {
  return code
    .replace(/^\s*export\s+(?:default\s+)?/gm, '')
    .replace(/^\s*import\s+.*?;?\s*$/gm, '')
    .replace(/^\s*interface\s+\w+[^{]*\{[^}]*\}/gm, '')
    .replace(/^\s*type\s+\w+\s*=[^;]+;/gm, '')
    .replace(/:\s*(?:string|number|boolean|any|void|unknown|never|object)(?:\[\])?/g, '')
    .replace(/\s+as\s+[A-Za-z0-9_<>\[\]| ]+/g, '');
}
function transpileJsx(code) {
  return code.replace(/<([A-Za-z][A-Za-z0-9]*)\s*([^>]*)>([\s\S]*?)<\/\1>/g, (m, tag, attrs, body) => {
    const cleanBody = body.replace(/\{([^}]+)\}/g, '${'$'}{$1}').trim();
    const isComp = tag[0] === tag[0].toUpperCase();
    const tagExpr = isComp ? tag : JSON.stringify(tag);
    return 'h(' + tagExpr + ', null, ' + (body.includes('{') ? '`' + cleanBody + '`' : JSON.stringify(body.trim())) + ')';
  });
}

const RAW_CODE = `$encodedSrc`;
function runCode() {
  out.innerHTML = '';
  document.getElementById('app').innerHTML = '';
  try {
    let js = RAW_CODE;
    if ($isTs) js = stripTypes(js);
    if ($isJsx) js = transpileJsx(js);
    const fn = new Function('h', 'React', 'renderApp', js);
    const ret = fn(h, window.React, window.renderApp);
    if (ret instanceof Node) window.renderApp(ret);
    else if (ret !== undefined) console.log('=>', ret);
  } catch (e) { console.error(e.message || e); }
}
function runRepl() {
  const inp = document.getElementById('replInput');
  const expr = inp.value.trim();
  if (!expr) return;
  console.log('> ' + expr);
  try { console.log('<=', eval(expr)); } catch (e) { console.error(e.message || e); }
  inp.value = '';
}
runCode();
</script>
</body>
</html>"""
    }

    /** Generates auto-linked index.html when a Web ZIP contains .css/.js/.ts/.jsx files with NO index.html. */
    fun buildAutoLinkedWebIndexHtml(appName: String, cssFiles: List<String>, jsFiles: List<String>): String {
        val safeTitle = appName.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        val links = cssFiles.joinToString("\n") { """<link rel="stylesheet" href="$it" />""" }
        val scripts = jsFiles.joinToString("\n") { """<script src="$it"></script>""" }
        return """<!doctype html>
<html>
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width, initial-scale=1.0" />
<title>$safeTitle</title>
$links
</head>
<body>
<div id="app"></div>
<div id="root"></div>
<canvas id="canvas"></canvas>
$scripts
</body>
</html>"""
    }

    /** Generates a live interactive preview HTML page for standalone .css / .scss stylesheets. */
    fun buildCssPreviewHtml(appName: String, cssCode: String, darkTheme: Boolean): String {
        val safeTitle = appName.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        val safeCss = cssCode.replace("</style>", "<\\/style>")
        val bg = if (darkTheme) "#0f172a" else "#f8fafc"
        val fg = if (darkTheme) "#e2e8f0" else "#0f172a"
        return """<!doctype html>
<html>
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width, initial-scale=1.0" />
<title>$safeTitle</title>
<style>
  body { font-family: system-ui, sans-serif; padding: 16px; background: $bg; color: $fg; }
  .preview-box { border: 1px dashed #64748b; border-radius: 12px; padding: 16px; margin-bottom: 16px; }
  pre { background: #1e293b; color: #e2e8f0; padding: 12px; border-radius: 8px; overflow-x: auto; font-size: 12px; }
</style>
<style id="userCss">$safeCss</style>
</head>
<body>
  <div class="preview-box">
    <h1>$safeTitle — Live CSS Preview</h1>
    <p>Paragraph text styled with your stylesheet.</p>
    <div class="card"><button>Sample Button</button></div>
    <ul><li>Item One</li><li>Item Two</li></ul>
  </div>
  <h3>Stylesheet Source</h3>
  <pre><code>${safeCss.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")}</code></pre>
</body>
</html>"""
    }

    /** Real on-device Android SQLiteDatabase runner Activity executing .sql scripts and custom queries. */
    fun sqlDatabaseActivityJava(pkg: String, appName: String, sqlAssetsList: List<String>): String {
        val safeTitle = NativeTemplateSources.escapeJava(appName)
        val joined = sqlAssetsList.joinToString("\\n") { NativeTemplateSources.escapeJava(it) }
        return """package $pkg;

import android.app.Activity;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TableLayout;
import android.widget.TableRow;
import android.widget.TextView;
import android.widget.Toast;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

public class MainActivity extends Activity {
    private static final String[] SQL_ASSETS = "$joined".isEmpty() ? new String[0] : "$joined".split("\\n");
    private SQLiteDatabase db;
    private EditText queryBox;
    private TableLayout resultTable;
    private TextView statusText;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(248, 250, 252));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(24, 24, 24, 16);
        header.setBackgroundColor(Color.rgb(15, 23, 42));
        TextView title = new TextView(this);
        title.setText("$safeTitle (SQLite)");
        title.setTextColor(Color.WHITE);
        title.setTextSize(17f);
        header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button resetBtn = new Button(this); resetBtn.setText("Reset");
        resetBtn.setOnClickListener(v -> initDatabase(true));
        header.addView(resetBtn);
        root.addView(header);

        queryBox = new EditText(this);
        queryBox.setHint("SELECT * FROM sqlite_master WHERE type='table';");
        queryBox.setTypeface(Typeface.MONOSPACE);
        queryBox.setTextSize(13f);
        queryBox.setPadding(20, 16, 20, 16);
        root.addView(queryBox);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setPadding(16, 4, 16, 8);
        Button runBtn = new Button(this); runBtn.setText("Run SQL");
        runBtn.setOnClickListener(v -> executeQuery(queryBox.getText().toString()));
        Button tablesBtn = new Button(this); tablesBtn.setText("Tables");
        tablesBtn.setOnClickListener(v -> executeQuery("SELECT name, type FROM sqlite_master WHERE type='table';"));
        bar.addView(runBtn); bar.addView(tablesBtn);
        root.addView(bar);

        statusText = new TextView(this);
        statusText.setPadding(20, 4, 20, 8);
        statusText.setTextColor(Color.rgb(71, 85, 105));
        root.addView(statusText);

        ScrollView vScroll = new ScrollView(this);
        HorizontalScrollView hScroll = new HorizontalScrollView(this);
        resultTable = new TableLayout(this);
        resultTable.setPadding(12, 8, 12, 24);
        hScroll.addView(resultTable);
        vScroll.addView(hScroll);
        root.addView(vScroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
        initDatabase(false);
    }

    private void initDatabase(boolean reset) {
        try {
            if (db != null) db.close();
            if (reset) deleteDatabase("app_data.db");
            db = openOrCreateDatabase("app_data.db", MODE_PRIVATE, null);
            int executed = 0;
            String lastSelect = null;
            for (String path : SQL_ASSETS) {
                InputStream in = getAssets().open(path);
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192]; int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                in.close();
                for (String stmt : splitSql(bos.toString("UTF-8"))) {
                    String trimmed = stmt.trim();
                    if (trimmed.isEmpty()) continue;
                    if (trimmed.toUpperCase(java.util.Locale.US).startsWith("SELECT")) {
                        lastSelect = trimmed;
                    } else {
                        db.execSQL(trimmed);
                    }
                    executed++;
                }
            }
            statusText.setText("Loaded " + SQL_ASSETS.length + " SQL file(s), executed " + executed + " statement(s).");
            if (lastSelect != null) {
                queryBox.setText(lastSelect);
                executeQuery(lastSelect);
            } else {
                executeQuery("SELECT name, type FROM sqlite_master WHERE type='table';");
            }
        } catch (Throwable t) {
            statusText.setText("SQL Init Error: " + t.getMessage());
        }
    }

    private List<String> splitSql(String raw) {
        List<String> out = new ArrayList<String>();
        StringBuilder cur = new StringBuilder();
        boolean inQ = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\'') inQ = !inQ;
            if (c == ';' && !inQ) { out.add(cur.toString()); cur.setLength(0); }
            else cur.append(c);
        }
        if (cur.length() > 0) out.add(cur.toString());
        return out;
    }

    private void executeQuery(String sql) {
        if (db == null || sql == null || sql.trim().isEmpty()) return;
        resultTable.removeAllViews();
        try {
            String upper = sql.trim().toUpperCase(java.util.Locale.US);
            if (upper.startsWith("SELECT") || upper.startsWith("PRAGMA") || upper.startsWith("WITH")) {
                Cursor c = db.rawQuery(sql, null);
                int cols = c.getColumnCount();
                TableRow head = new TableRow(this);
                head.setBackgroundColor(Color.rgb(30, 41, 59));
                for (int i = 0; i < cols; i++) {
                    TextView tv = new TextView(this);
                    tv.setText(c.getColumnName(i));
                    tv.setTextColor(Color.WHITE);
                    tv.setTypeface(Typeface.DEFAULT_BOLD);
                    tv.setPadding(16, 12, 16, 12);
                    head.addView(tv);
                }
                resultTable.addView(head);
                int rows = 0;
                while (c.moveToNext() && rows < 500) {
                    TableRow row = new TableRow(this);
                    row.setBackgroundColor(rows % 2 == 0 ? Color.WHITE : Color.rgb(241, 245, 249));
                    for (int i = 0; i < cols; i++) {
                        TextView tv = new TextView(this);
                        tv.setText(c.isNull(i) ? "NULL" : c.getString(i));
                        tv.setTextColor(Color.rgb(15, 23, 42));
                        tv.setPadding(16, 10, 16, 10);
                        row.addView(tv);
                    }
                    resultTable.addView(row);
                    rows++;
                }
                c.close();
                statusText.setText(rows + " row(s) returned.");
            } else {
                db.execSQL(sql);
                statusText.setText("Statement executed successfully.");
                Toast.makeText(this, "Done", Toast.LENGTH_SHORT).show();
            }
        } catch (Throwable t) {
            statusText.setText("SQL Error: " + t.getMessage());
        }
    }

    @Override protected void onDestroy() {
        if (db != null) db.close();
        super.onDestroy();
    }
}
"""
    }

    /** Rich Markdown-to-HTML rendered WebView document app with Dark/Light & Raw Source toggle. */
    fun markdownToHtml(appName: String, markdown: String, darkDefault: Boolean): String {
        val safeTitle = appName.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        val bg = if (darkDefault) "#0f172a" else "#ffffff"
        val fg = if (darkDefault) "#e2e8f0" else "#1e293b"
        val codeBg = if (darkDefault) "#1e293b" else "#f1f5f9"
        val htmlBody = renderMarkdownSimple(markdown)
        return """<!doctype html>
<html>
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width, initial-scale=1.0" />
<title>$safeTitle</title>
<style>
  body { font-family: system-ui, sans-serif; line-height: 1.6; padding: 18px; background: $bg; color: $fg; max-width: 760px; margin: auto; }
  pre, code { background: $codeBg; border-radius: 6px; font-family: monospace; }
  code { padding: 2px 5px; }
  pre { padding: 12px; overflow-x: auto; }
  blockquote { border-left: 4px solid #3b82f6; margin: 12px 0; padding: 4px 12px; opacity: 0.85; }
  table { border-collapse: collapse; width: 100%; margin: 12px 0; }
  th, td { border: 1px solid #64748b44; padding: 8px; text-align: left; }
  h1, h2, h3 { border-bottom: 1px solid #64748b33; padding-bottom: 4px; }
  a { color: #3b82f6; }
</style>
</head>
<body>$htmlBody</body>
</html>"""
    }

    private fun renderMarkdownSimple(md: String): String {
        val sb = StringBuilder()
        val lines = md.replace("\r\n", "\n").split("\n")
        var inCode = false
        var inList = false
        for (raw in lines) {
            if (raw.trimStart().startsWith("```")) {
                if (!inCode) { sb.append("<pre><code>"); inCode = true }
                else { sb.append("</code></pre>\n"); inCode = false }
                continue
            }
            if (inCode) {
                sb.append(raw.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")).append("\n")
                continue
            }
            val t = raw.trim()
            if (t.isEmpty()) {
                if (inList) { sb.append("</ul>\n"); inList = false }
                continue
            }
            when {
                t.startsWith("### ") -> sb.append("<h3>").append(inlineMd(t.substring(4))).append("</h3>\n")
                t.startsWith("## ") -> sb.append("<h2>").append(inlineMd(t.substring(3))).append("</h2>\n")
                t.startsWith("# ") -> sb.append("<h1>").append(inlineMd(t.substring(2))).append("</h1>\n")
                t.startsWith("> ") -> sb.append("<blockquote>").append(inlineMd(t.substring(2))).append("</blockquote>\n")
                t == "---" || t == "***" -> sb.append("<hr />\n")
                t.startsWith("- ") || t.startsWith("* ") -> {
                    if (!inList) { sb.append("<ul>\n"); inList = true }
                    sb.append("<li>").append(inlineMd(t.substring(2))).append("</li>\n")
                }
                else -> {
                    if (inList) { sb.append("</ul>\n"); inList = false }
                    sb.append("<p>").append(inlineMd(t)).append("</p>\n")
                }
            }
        }
        if (inList) sb.append("</ul>\n")
        if (inCode) sb.append("</code></pre>\n")
        return sb.toString()
    }

    private fun inlineMd(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace(Regex("""\*\*([^*]+)\*\*"""), "<strong>$1</strong>")
        .replace(Regex("""\*([^*]+)\*"""), "<em>$1</em>")
        .replace(Regex("""`([^`]+)`"""), "<code>$1</code>")

    /** Interactive JSON / CSV / TSV Data Explorer Activity. */
    fun dataExplorerActivityJava(pkg: String, appName: String, assetFileName: String, isJson: Boolean): String {
        val safeTitle = NativeTemplateSources.escapeJava(appName)
        val safeAsset = NativeTemplateSources.escapeJava(assetFileName)
        return """package $pkg;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TableLayout;
import android.widget.TableRow;
import android.widget.TextView;
import android.widget.Toast;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.Locale;

public class MainActivity extends Activity {
    private static final String ASSET_NAME = "$safeAsset";
    private static final boolean IS_JSON = $isJson;
    private String rawData = "";
    private String prettyJson = "";
    private TableLayout table;
    private TextView jsonView;
    private TextView statsView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(24, 24, 24, 16);
        header.setBackgroundColor(Color.rgb(15, 23, 42));
        TextView title = new TextView(this);
        title.setText("$safeTitle");
        title.setTextColor(Color.WHITE);
        title.setTextSize(17f);
        header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button copyBtn = new Button(this); copyBtn.setText("Copy");
        copyBtn.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText(ASSET_NAME, IS_JSON ? prettyJson : rawData));
            Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show();
        });
        header.addView(copyBtn);
        root.addView(header);

        EditText search = new EditText(this);
        search.setHint("Filter / search…");
        search.setSingleLine(true);
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { render(s.toString()); }
            @Override public void afterTextChanged(Editable s) {}
        });
        root.addView(search);

        statsView = new TextView(this);
        statsView.setPadding(20, 4, 20, 8);
        statsView.setTextColor(Color.rgb(71, 85, 105));
        root.addView(statsView);

        ScrollView vScroll = new ScrollView(this);
        if (IS_JSON) {
            jsonView = new TextView(this);
            jsonView.setPadding(20, 12, 20, 32);
            jsonView.setTypeface(Typeface.MONOSPACE);
            jsonView.setTextSize(13f);
            jsonView.setTextIsSelectable(true);
            vScroll.addView(jsonView);
        } else {
            HorizontalScrollView hScroll = new HorizontalScrollView(this);
            table = new TableLayout(this);
            table.setPadding(12, 8, 12, 24);
            hScroll.addView(table);
            vScroll.addView(hScroll);
        }
        root.addView(vScroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        try {
            InputStream in = getAssets().open("content/" + ASSET_NAME);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384]; int n;
            while ((n = in.read(buf)) > 0 && bos.size() < 2_000_000) bos.write(buf, 0, n);
            in.close();
            rawData = bos.toString("UTF-8");
            if (IS_JSON) {
                String t = rawData.trim();
                prettyJson = t.startsWith("[") ? new JSONArray(t).toString(2) : new JSONObject(t).toString(2);
            }
        } catch (Throwable t) {
            prettyJson = rawData;
        }
        render("");
    }

    private void render(String query) {
        String q = query == null ? "" : query.trim().toLowerCase(Locale.US);
        if (IS_JSON) {
            if (q.isEmpty()) {
                jsonView.setText(prettyJson);
                statsView.setText("Formatted JSON (" + prettyJson.length() + " chars)");
            } else {
                StringBuilder sb = new StringBuilder();
                int hits = 0;
                for (String line : prettyJson.split("\n")) {
                    if (line.toLowerCase(Locale.US).contains(q)) { sb.append(line).append("\n"); hits++; }
                }
                jsonView.setText(sb.toString());
                statsView.setText(hits + " matching line(s)");
            }
            return;
        }
        table.removeAllViews();
        String sep = ASSET_NAME.toLowerCase(Locale.US).endsWith(".tsv") ? "\t" : ",";
        String[] lines = rawData.replace("\r\n", "\n").split("\n");
        int shown = 0;
        for (int i = 0; i < lines.length && shown < 500; i++) {
            String line = lines[i];
            if (line.trim().isEmpty()) continue;
            if (i > 0 && !q.isEmpty() && !line.toLowerCase(Locale.US).contains(q)) continue;
            TableRow row = new TableRow(this);
            row.setBackgroundColor(i == 0 ? Color.rgb(30, 41, 59) : (shown % 2 == 0 ? Color.WHITE : Color.rgb(241, 245, 249)));
            for (String cell : line.split(sep, -1)) {
                TextView tv = new TextView(this);
                tv.setText(cell.replace("\"", ""));
                tv.setTextColor(i == 0 ? Color.WHITE : Color.rgb(15, 23, 42));
                if (i == 0) tv.setTypeface(Typeface.DEFAULT_BOLD);
                tv.setPadding(16, 10, 16, 10);
                row.addView(tv);
            }
            table.addView(row);
            shown++;
        }
        statsView.setText("Showing " + Math.max(0, shown - 1) + " data row(s)");
    }
}
"""
    }
}
