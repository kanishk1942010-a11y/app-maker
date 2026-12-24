package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Save
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.ui.theme.JetBrainsMonoFamily

data class StudioFile(
    val name: String,
    val content: String
)

private data class StudioTemplate(
    val id: String,
    val label: String,
    val defaultAppName: String,
    val defaultPackage: String,
    val files: List<StudioFile>
)

private val STUDIO_TEMPLATES = listOf(
    StudioTemplate(
        id = "web",
        label = "HTML/CSS/JS",
        defaultAppName = "Web App",
        defaultPackage = "com.example.webapp",
        files = listOf(
            StudioFile(
                name = "index.html",
                content = """<!doctype html>
<html>
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1.0" />
  <link rel="stylesheet" href="style.css" />
</head>
<body>
  <main class="card">
    <h1>Hello APK</h1>
    <p id="count">Taps: 0</p>
    <button onclick="inc()">Tap Me</button>
  </main>
  <script src="app.js"></script>
</body>
</html>"""
            ),
            StudioFile(
                name = "style.css",
                content = """body { font-family: system-ui, sans-serif; display: grid; place-items: center; min-height: 100vh; margin: 0; background: #0f172a; color: #f8fafc; }
.card { background: #1e293b; padding: 28px; border-radius: 16px; text-align: center; min-width: 240px; }
button { background: #3b82f6; color: #fff; border: 0; padding: 12px 22px; border-radius: 10px; font-size: 16px; font-weight: 600; }"""
            ),
            StudioFile(
                name = "app.js",
                content = """let taps = 0;
function inc() {
  taps++;
  document.getElementById('count').textContent = 'Taps: ' + taps;
}"""
            )
        )
    ),
    StudioTemplate(
        id = "python",
        label = "Python",
        defaultAppName = "Python App",
        defaultPackage = "com.example.pyapp",
        files = listOf(
            StudioFile(
                name = "main.py",
                content = """import math
from helper import greet

def fact(n):
    return 1 if n <= 1 else n * fact(n - 1)

print(greet("ZIP2APK"))
for i in range(1, 6):
    print(f"{i}! = {fact(i)}")
print("sqrt(16) =", math.sqrt(16))
name = input("Your name: ")
print(f"Welcome, {name}!")"""
            ),
            StudioFile(
                name = "helper.py",
                content = "def greet(user):\n    return f\"Hello, {user} from MiniPython!\""
            )
        )
    ),
    StudioTemplate(
        id = "js_ts",
        label = "JS / TS",
        defaultAppName = "Script App",
        defaultPackage = "com.example.tsapp",
        files = listOf(
            StudioFile(
                name = "app.ts",
                content = """const items: string[] = ["Kotlin", "Python", "TypeScript", "SQL"];
function summarize(list: string[]): string {
  return "Running " + list.length + " runtimes: " + list.join(", ");
}
console.log(summarize(items));"""
            )
        )
    ),
    StudioTemplate(
        id = "sql",
        label = "SQLite SQL",
        defaultAppName = "Notes DB",
        defaultPackage = "com.example.sqldb",
        files = listOf(
            StudioFile(
                name = "schema.sql",
                content = """CREATE TABLE notes (id INTEGER PRIMARY KEY, title TEXT, done INTEGER);
INSERT INTO notes (title, done) VALUES ('Build APK on phone', 1);
INSERT INTO notes (title, done) VALUES ('Run offline SQLite query', 0);
SELECT * FROM notes;"""
            )
        )
    ),
    StudioTemplate(
        id = "java",
        label = "Java Activity",
        defaultAppName = "Java Native",
        defaultPackage = "com.example.javanative",
        files = listOf(
            StudioFile(
                name = "MainActivity.java",
                content = """package com.example.javanative;

import android.app.Activity;
import android.os.Bundle;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

public class MainActivity extends Activity {
    private int count = 0;
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(48, 96, 48, 48);
        TextView tv = new TextView(this);
        tv.setText("Native Java APK — Taps: 0");
        tv.setTextSize(20f);
        Button btn = new Button(this);
        btn.setText("Increment");
        btn.setOnClickListener(v -> tv.setText("Native Java APK — Taps: " + (++count)));
        box.addView(tv);
        box.addView(btn);
        setContentView(box);
    }
}"""
            )
        )
    ),
    StudioTemplate(
        id = "kotlin",
        label = "Kotlin",
        defaultAppName = "Kotlin App",
        defaultPackage = "com.example.kotlinapp",
        files = listOf(
            StudioFile(
                name = "Main.kt",
                content = """package com.example.kotlinapp

fun main() {
    val nums = listOf(1, 2, 3, 4, 5)
    println("Sum = ${'$'}{nums.sum()}")
    println("Squares = ${'$'}{nums.map { it * it }}")
}"""
            )
        )
    ),
    StudioTemplate(
        id = "markdown",
        label = "Markdown",
        defaultAppName = "Docs Reader",
        defaultPackage = "com.example.docs",
        files = listOf(
            StudioFile(
                name = "README.md",
                content = """# Offline Docs App

Built directly inside **Code Studio**.

- Supports headings, lists, quotes
- Supports `inline code` and fenced blocks

> Works 100% offline inside a native Android APK."""
            )
        )
    ),
    StudioTemplate(
        id = "data",
        label = "CSV Data",
        defaultAppName = "Data Table",
        defaultPackage = "com.example.datatable",
        files = listOf(
            StudioFile(
                name = "data.csv",
                content = """Name,Role,City
Aarav,Android Dev,Mumbai
Priya,Designer,Bengaluru
Rohan,Backend,Delhi"""
            )
        )
    ),
    StudioTemplate(
        id = "c",
        label = "C",
        defaultAppName = "C App",
        defaultPackage = "com.example.capp",
        files = listOf(
            StudioFile(
                name = "main.c",
                content = """#include <stdio.h>

int fact(int n) {
    if (n <= 1) return 1;
    return n * fact(n - 1);
}

int main() {
    printf("Hello from C on Android!\n");
    for (int i = 1; i <= 5; i++) {
        printf("%d! = %d\n", i, fact(i));
    }
    return 0;
}"""
            )
        )
    ),
    StudioTemplate(
        id = "cpp",
        label = "C++",
        defaultAppName = "C++ App",
        defaultPackage = "com.example.cppapp",
        files = listOf(
            StudioFile(
                name = "main.cpp",
                content = """#include <iostream>
using namespace std;

int square(int x) {
    return x * x;
}

int main() {
    cout << "Hello from C++!" << endl;
    for (int i = 1; i <= 5; i++) {
        cout << i << "^2 = " << square(i) << endl;
    }
    return 0;
}"""
            )
        )
    ),
    StudioTemplate(
        id = "csharp",
        label = "C#",
        defaultAppName = "C# App",
        defaultPackage = "com.example.csapp",
        files = listOf(
            StudioFile(
                name = "Program.cs",
                content = """using System;

class Program {
    static int Add(int a, int b) {
        return a + b;
    }
    static void Main() {
        string name = "ZIP2APK";
        Console.WriteLine($"Hello from C#, {name}!");
        Console.WriteLine("12 + 30 = " + Add(12, 30));
    }
}"""
            )
        )
    ),
    StudioTemplate(
        id = "go",
        label = "Go",
        defaultAppName = "Go App",
        defaultPackage = "com.example.goapp",
        files = listOf(
            StudioFile(
                name = "main.go",
                content = """package main
import "fmt"

func fib(n int) int {
    if n <= 1 {
        return n
    }
    return fib(n-1) + fib(n-2)
}

func main() {
    fmt.Println("Hello from Go!")
    for i := 0; i < 8; i++ {
        fmt.Printf("fib(%d) = %d\n", i, fib(i))
    }
}"""
            )
        )
    ),
    StudioTemplate(
        id = "rust",
        label = "Rust",
        defaultAppName = "Rust App",
        defaultPackage = "com.example.rustapp",
        files = listOf(
            StudioFile(
                name = "main.rs",
                content = """fn fact(n: i32) -> i32 {
    if n <= 1 {
        return 1;
    }
    return n * fact(n - 1);
}

fn main() {
    let name = "Android";
    println!("Hello from Rust on {}!", name);
    for i in 1..6 {
        println!("{}! = {}", i, fact(i));
    }
}"""
            )
        )
    ),
    StudioTemplate(
        id = "php",
        label = "PHP",
        defaultAppName = "PHP App",
        defaultPackage = "com.example.phpapp",
        files = listOf(
            StudioFile(
                name = "index.php",
                content = """<!doctype html>
<html>
<body style="font-family:sans-serif;padding:20px;background:#0f172a;color:#f8fafc;">
  <h2><?php echo "Hello from Offline PHP!"; ?></h2>
  <ul>
  <?php
    for (${'$'}i = 1; ${'$'}i <= 5; ${'$'}i++) {
      echo "<li>Item #${'$'}i — Square: " . (${'$'}i * ${'$'}i) . "</li>";
    }
  ?>
  </ul>
</body>
</html>"""
            )
        )
    ),
    StudioTemplate(
        id = "ruby",
        label = "Ruby",
        defaultAppName = "Ruby App",
        defaultPackage = "com.example.rubyapp",
        files = listOf(
            StudioFile(
                name = "main.rb",
                content = """def greet(name)
  "Hello, #{name} from Ruby!"
end

puts greet("ZIP2APK")
sum = 0
5.times do |i|
  sum = sum + (i + 1)
  puts "Step #{i + 1}: sum = #{sum}"
end"""
            )
        )
    ),
    StudioTemplate(
        id = "dart",
        label = "Dart",
        defaultAppName = "Dart App",
        defaultPackage = "com.example.dartapp",
        files = listOf(
            StudioFile(
                name = "main.dart",
                content = """int doubleIt(int x) {
  return x * 2;
}

void main() {
  var lang = "Dart";
  print("Hello from ${'$'}lang!");
  for (var i = 1; i <= 5; i++) {
    print("double(${'$'}i) = ${'$'}{doubleIt(i)}");
  }
}"""
            )
        )
    ),
    StudioTemplate(
        id = "swift",
        label = "Swift",
        defaultAppName = "Swift App",
        defaultPackage = "com.example.swiftapp",
        files = listOf(
            StudioFile(
                name = "main.swift",
                content = """func greet(_ name: String) -> String {
    return "Hello, \(name) from Swift!"
}

let lang = "Swift"
print(greet("ZIP2APK"))
for i in 1...5 {
    print("Item \(i) -> \(i * 10)")
}"""
            )
        )
    ),
    StudioTemplate(
        id = "lua",
        label = "Lua",
        defaultAppName = "Lua App",
        defaultPackage = "com.example.luaapp",
        files = listOf(
            StudioFile(
                name = "main.lua",
                content = """function fact(n)
    if n <= 1 then
        return 1
    end
    return n * fact(n - 1)
end

print("Hello from Lua!")
for i = 1, 5 do
    print(i .. "! = " .. fact(i))
end"""
            )
        )
    ),
    StudioTemplate(
        id = "shell",
        label = "Shell",
        defaultAppName = "Shell Script",
        defaultPackage = "com.example.shellapp",
        files = listOf(
            StudioFile(
                name = "run.sh",
                content = """#!/bin/bash
NAME="Android"
echo "Hello from Shell on ${'$'}NAME!"
TOTAL=0
for i in 1 2 3 4 5; do
    TOTAL=${'$'}((TOTAL + i))
    echo "i=${'$'}i total=${'$'}TOTAL"
done"""
            )
        )
    ),
    StudioTemplate(
        id = "r",
        label = "R",
        defaultAppName = "R Stats",
        defaultPackage = "com.example.rapp",
        files = listOf(
            StudioFile(
                name = "analysis.R",
                content = """scores <- c(72, 85, 91, 68, 94)
cat("Scores count:", length(scores), "\n")
cat("Total:", sum(scores), "\n")
cat("Mean:", mean(scores), "\n")
cat("Max:", max(scores), "\n")"""
            )
        )
    ),
    StudioTemplate(
        id = "perl",
        label = "Perl",
        defaultAppName = "Perl Script",
        defaultPackage = "com.example.perlapp",
        files = listOf(
            StudioFile(
                name = "main.pl",
                content = """my ${'$'}name = "ZIP2APK";
print "Hello from Perl, ${'$'}name!\n";
for (my ${'$'}i = 1; ${'$'}i <= 5; ${'$'}i++) {
    my ${'$'}sq = ${'$'}i * ${'$'}i;
    print "${'$'}i^2 = ${'$'}sq\n";
}"""
            )
        )
    ),
    StudioTemplate(
        id = "css",
        label = "CSS",
        defaultAppName = "CSS Preview",
        defaultPackage = "com.example.csspreview",
        files = listOf(
            StudioFile(
                name = "styles.css",
                content = """body { font-family: system-ui, sans-serif; }
.card { border-radius: 16px; padding: 20px; border: 1px solid #38bdf8; }
button { background: linear-gradient(135deg, #6366f1, #06b6d4); color: white; border: 0; padding: 12px 20px; border-radius: 10px; }"""
            )
        )
    )
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CodeStudioScreen(
    isBuilding: Boolean,
    onBackClick: () -> Unit,
    onBuildApk: (appName: String, packageName: String, files: List<StudioFile>) -> Unit,
    onSaveZip: (appName: String, files: List<StudioFile>) -> Unit,
    modifier: Modifier = Modifier
) {
    var selectedTemplateId by remember { mutableStateOf(STUDIO_TEMPLATES.first().id) }
    var appName by remember { mutableStateOf(STUDIO_TEMPLATES.first().defaultAppName) }
    var packageName by remember { mutableStateOf(STUDIO_TEMPLATES.first().defaultPackage) }
    val files = remember {
        mutableStateListOf<StudioFile>().apply { addAll(STUDIO_TEMPLATES.first().files) }
    }
    var activeIndex by remember { mutableIntStateOf(0) }
    var showAddFileDialog by remember { mutableStateOf(false) }
    var newFileName by remember { mutableStateOf("") }

    val safeIndex = activeIndex.coerceIn(0, (files.size - 1).coerceAtLeast(0))
    val currentFile = files.getOrNull(safeIndex)

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.code_studio_title)) },
                navigationIcon = {
                    IconButton(
                        onClick = onBackClick,
                        modifier = Modifier.testTag("studio_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.cd_back)
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentAlignment = Alignment.TopCenter
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 720.dp)
                    .fillMaxSize()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = stringResource(R.string.studio_templates_label),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    STUDIO_TEMPLATES.forEach { tpl ->
                        FilterChip(
                            selected = selectedTemplateId == tpl.id,
                            onClick = {
                                selectedTemplateId = tpl.id
                                appName = tpl.defaultAppName
                                packageName = tpl.defaultPackage
                                files.clear()
                                files.addAll(tpl.files)
                                activeIndex = 0
                            },
                            label = { Text(tpl.label) },
                            modifier = Modifier.testTag("studio_tpl_${tpl.id}")
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = appName,
                        onValueChange = { appName = it },
                        label = { Text(stringResource(R.string.app_name_field_label)) },
                        singleLine = true,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("studio_app_name")
                    )
                    OutlinedTextField(
                        value = packageName,
                        onValueChange = { packageName = it },
                        label = { Text(stringResource(R.string.package_name_field_label)) },
                        singleLine = true,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("studio_package_name")
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    files.forEachIndexed { idx, file ->
                        FilterChip(
                            selected = idx == safeIndex,
                            onClick = { activeIndex = idx },
                            label = { Text(file.name) },
                            modifier = Modifier.testTag("studio_file_tab_$idx")
                        )
                    }
                    IconButton(
                        onClick = {
                            newFileName = ""
                            showAddFileDialog = true
                        },
                        modifier = Modifier.testTag("studio_add_file_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Add,
                            contentDescription = stringResource(R.string.cd_studio_add_file)
                        )
                    }
                    if (files.size > 1 && currentFile != null) {
                        IconButton(
                            onClick = {
                                files.removeAt(safeIndex)
                                activeIndex = (safeIndex - 1).coerceAtLeast(0)
                            },
                            modifier = Modifier.testTag("studio_delete_file_button")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Delete,
                                contentDescription = stringResource(R.string.cd_studio_delete_file),
                                tint = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }

                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    shape = MaterialTheme.shapes.medium,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLowest
                    )
                ) {
                    if (currentFile != null) {
                        val vScroll = rememberScrollState()
                        val hScroll = rememberScrollState()
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(vScroll)
                                .horizontalScroll(hScroll)
                                .padding(12.dp)
                        ) {
                            BasicTextField(
                                value = currentFile.content,
                                onValueChange = { updated ->
                                    if (safeIndex in files.indices) {
                                        files[safeIndex] = currentFile.copy(content = updated)
                                    }
                                },
                                textStyle = TextStyle(
                                    fontFamily = JetBrainsMonoFamily,
                                    fontSize = 13.sp,
                                    lineHeight = 20.sp,
                                    color = MaterialTheme.colorScheme.onSurface
                                ),
                                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("studio_code_editor")
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = { onSaveZip(appName.ifBlank { "StudioApp" }, files.toList()) },
                        enabled = !isBuilding && files.isNotEmpty(),
                        modifier = Modifier
                            .weight(1f)
                            .height(50.dp)
                            .testTag("studio_save_zip_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Save,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(stringResource(R.string.studio_save_zip))
                    }
                    Button(
                        onClick = {
                            onBuildApk(
                                appName.ifBlank { "Studio App" },
                                packageName.ifBlank { "com.example.studioapp" },
                                files.toList()
                            )
                        },
                        enabled = !isBuilding && files.isNotEmpty(),
                        modifier = Modifier
                            .weight(1.3f)
                            .height(50.dp)
                            .testTag("studio_build_apk_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.PlayArrow,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(stringResource(R.string.studio_build_apk))
                    }
                }
            }
        }
    }

    if (showAddFileDialog) {
        AlertDialog(
            onDismissRequest = { showAddFileDialog = false },
            title = { Text(stringResource(R.string.studio_add_file_title)) },
            text = {
                OutlinedTextField(
                    value = newFileName,
                    onValueChange = { newFileName = it },
                    label = { Text(stringResource(R.string.studio_filename_label)) },
                    placeholder = { Text("helper.py / style.css / app.js") },
                    singleLine = true,
                    modifier = Modifier.testTag("studio_new_filename_input")
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val clean = newFileName.trim().replace(Regex("""[^A-Za-z0-9._/-]"""), "_")
                        if (clean.isNotBlank()) {
                            files.add(StudioFile(name = clean, content = ""))
                            activeIndex = files.lastIndex
                        }
                        showAddFileDialog = false
                    },
                    modifier = Modifier.testTag("studio_confirm_add_file")
                ) {
                    Text(stringResource(R.string.studio_add_action))
                }
            },
            dismissButton = {
                TextButton(onClick = { showAddFileDialog = false }) {
                    Text(stringResource(R.string.cancel_action))
                }
            }
        )
    }
}
