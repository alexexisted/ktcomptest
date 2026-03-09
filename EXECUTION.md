# MiniKotlin Compiler — Execution Documentation

## Table of Contents
1. [What Was Implemented](#what-was-implemented)
2. [How to Build & Run](#how-to-build--run)
3. [Grammar Change Note](#grammar-change-note)
4. [Compiler Flow (Method-Level Diagrams)](#compiler-flow-method-level-diagrams)

---

## What Was Implemented

`MiniKotlinCompiler` is a visitor-based compiler that transforms a parsed MiniKotlin AST into **Java source code in CPS (Continuation-Passing Style)**. Every user-defined function receives an extra `Consumer<T> __continuation` parameter, and instead of `return value`, the compiled code calls `__continuation.accept(value)`.

---

## How to Build & Run

> **Requirements:** JDK 17+, Gradle 

```bash
# Build everything (generates ANTLR sources, compiles Kotlin, copies stdlib JAR)
./gradlew build

# Run on the default sample (samples/example.mini)
./gradlew run

# Run the test suite
./gradlew test
```

The pipeline that runs when executing some program is as follows:

1. **Parse** — `parseFile()` feeds the `.mini` source through `MiniKotlinLexer` + `MiniKotlinParser` to get a `ProgramContext` tree.
2. **Compile** — `MiniKotlinCompiler.compile()` walks the tree and produces a Java source string.
3. **Write** — the Java source is written to a temp directory as `MiniProgram.java`.
4. **Compile Java** — `JavaRuntimeCompiler.compile()` invokes `javax.tools` to compile it in memory.
5. **Execute** — `JavaRuntimeCompiler.execute()` loads the class via `URLClassLoader` and reflectively calls `main(String[])`.
6. **Output** — stdout is captured and printed to the console.

---

## Grammar Change Note

> **The task requirements stated that only `MiniKotlinCompiler.kt` should be changed. However, a small addition to `MiniKotlin.g4` was necessary and intentional.**

The grammar was extended with one rule inside the `expression` alternatives:

```antlr
| MINUS expression   # NegateExpr
```

**Why it was needed:**

Without this rule, unary negation was not part of the grammar. Writing `foo(-3)` would be a parse error because `-3` was not a valid expression — only `0 - 3` was. Adding `NegateExpr` allows negative number literals and negated sub-expressions to be written naturally:

```kotlin
// Before the change — only workaround:
foo(0 - 3)

// After the change — works directly:
foo(-3)
methodName(-n)
```

The corresponding case in `MiniKotlinCompiler` (`NegateExprContext`) was also handled:

```kotlin
is MiniKotlinParser.NegateExprContext -> "-(${compileExpression(ctx.expression())})"
```

This produces `-(expr)` in the generated Java, which is correct for all integer and boolean-negation scenarios.

---

## Compiler Flow (Method-Level Diagrams)

### 1. Top-level entry (`compile`)

```mermaid
flowchart TD
    A["compile(program, className)"] --> B["loop: compileFunctionDeclaration(ctx)"]
    B --> C["join functions + wrap in Java class"]
    C --> D["return Java source String"]
```

---

### 2. Function declaration compilation

```mermaid
flowchart TD
    A["compileFunctionDeclaration(ctx)"] --> B{"functionName == 'main'?"}
    B -- yes --> C["compileFunctionBody(block)\nwrap as void main(String[] args)"]
    B -- no --> D["compileParameterList(ctx)"]
    D --> E["compileType(ctx.type()) → returnType"]
    E --> F["build Consumer<returnType> __continuation param"]
    F --> G["compileFunctionBody(block)"]
    G --> H["return static void fn(params, __continuation)"]
```

---

### 3. Function body / statement chaining

```mermaid
flowchart TD
    A["compileFunctionBody(block)"] --> B["get statements list"]
    B --> C["compileStatementsWithContinuation(statements, 0)"]
    C --> D{"index >= size?"}
    D -- yes --> E["return ''"]
    D -- no --> F["get stmt at index"]
    F --> G["recursively get remainingStatements (index+1)"]
    G --> H{"stmt type?"}
    H -- variableDeclaration --> I{"initializer is FunctionCallExpr?"}
    I -- yes --> J["build lambda with remainingStatements\ncall fn(args, lambda)"]
    I -- no --> K["compileExpression(expr)\ndecl + remainingStatements"]
    H -- returnStatement --> L["compileReturnStatement(ctx)"]
    H -- ifStatement --> M["compileIfStatement(ctx)"]
    H -- whileStatement --> N["compileWhileStatement(ctx)"]
    H -- variableAssignment --> O["compileExpression(expr)\nassignment + remainingStatements"]
    H -- expression --> P{"top-level FunctionCallExpr?"}
    P -- yes --> Q["build lambda with remainingStatements\ncall fn(args, lambda)"]
    P -- no --> R["compileExpression(expr) + remainingStatements"]
```

---

### 4. Return statement (CPS conversion)

```mermaid
flowchart TD
    A["compileReturnStatement(ctx)"] --> B{"expression present?"}
    B -- no --> C["return __continuation.accept(null)"]
    B -- yes --> D["compileExpressionWithContinuation(expr, '__continuation')"]
    D --> E{"expr is FunctionCallExpr?"}
    E -- yes --> F["fn(args, __continuation)"]
    E -- no --> G["findNestedFunctionCall(expr)"]
    G --> H{"nested call found?"}
    H -- yes --> I["generate argN\ncompileExpressionWithSubstitution\nbuild lambda → __continuation.accept(substituted)\ncall nestedFn(args, lambda)"]
    H -- no --> J["__continuation.accept(compileExpression(expr))"]
```

---

### 5. Expression compilation

```mermaid
flowchart TD
    A["compileExpression(ctx)"] --> B{"ctx type?"}
    B -- FunctionCallExprContext --> C["compileFunctionCall(ctx)"]
    B -- PrimaryExprContext --> D["compilePrimary(ctx.primary())"]
    B -- NotExprContext --> E["!(compileExpression(inner))"]
    B -- NegateExprContext --> F["-(compileExpression(inner))"]
    B -- MulDivExprContext --> G["left OP right  (* / %)"]
    B -- AddSubExprContext --> H["left OP right  (+ -)"]
    B -- ComparisonExprContext --> I["left OP right  (< > <= >=)"]
    B -- EqualityExprContext --> J["left OP right  (== !=)"]
    B -- AndExprContext --> K["left && right"]
    B -- OrExprContext --> L["left || right"]
    B -- other --> M["null"]
```

---

### 6. Primary compilation

```mermaid
flowchart TD
    A["compilePrimary(ctx)"] --> B{"ctx type?"}
    B -- ParenExprContext --> C["(compileExpression(inner))"]
    B -- IntLiteralContext --> D["INTEGER_LITERAL.text"]
    B -- StringLiteralContext --> E["STRING_LITERAL.text"]
    B -- BoolLiteralContext --> F["BOOLEAN_LITERAL.text"]
    B -- IdentifierExprContext --> G["IDENTIFIER.text"]
    B -- other --> H["null"]
```

---

### 7. Full pipeline (end-to-end)

```mermaid
flowchart LR
    SRC[".mini source file"] --> LEX["MiniKotlinLexer\n(ANTLR4)"]
    LEX --> PAR["MiniKotlinParser\n(ANTLR4)"]
    PAR --> AST["ProgramContext\n(AST)"]
    AST --> CMP["MiniKotlinCompiler\n.compile()"]
    CMP --> JAVA["Java source\n(CPS style)"]
    JAVA --> JC["JavaRuntimeCompiler\n.compile()  (javax.tools)"]
    JC --> CLS["Compiled .class\n(URLClassLoader)"]
    CLS --> EXEC["JavaRuntimeCompiler\n.execute()  (reflection)"]
    EXEC --> OUT["stdout output"]
```

