package org.example.compiler

import MiniKotlinBaseVisitor
import MiniKotlinParser

/**
 * Main compiler class that transforms MiniKotlin parse trees into Java source code.
 * Uses CPS-style code generation for function calls and returns.
 */
class MiniKotlinCompiler : MiniKotlinBaseVisitor<String>() {

    var argCounter = 0 //counter to generate unique argument names for continuations

    //set of reserved words in Java that cannot be used as function names
    private val javaReservedWords = setOf(
        "double", "float", "int", "long", "short", "byte", "char", "boolean",
        "class", "interface", "enum", "abstract", "final", "static", "void",
        "if", "else", "while", "for", "do", "switch", "case", "break",
        "continue", "return", "new", "this", "super", "null", "true", "false",
        "import", "package", "extends", "implements", "throws", "throw",
        "try", "catch", "finally", "instanceof", "synchronized", "volatile"
    )

    /**
     * Returns a Java-safe function name by suffixing reserved words.
     *
     * @param name original function name
     * @return safe function name for generated Java code
     */
    private fun safeFunctionName(name: String): String {
        return if (name in javaReservedWords) "${name}_fn" else name
    }

    /**
     * Entry point for compiling a MiniKotlin program into Java code.
     *
     * @param program parsed program context
     * @param className generated Java class name
     * @return complete Java source as text
     */
    fun compile(program: MiniKotlinParser.ProgramContext, className: String = "MiniProgram"): String {
        //list to collect all compiled function declarations
        val functions = mutableListOf<String>()

        //iterate through all function declarations in the program
        for (functionDecl in program.functionDeclaration()) {
            //compile each function to Java and add to the list
            functions.add(compileFunctionDeclaration(functionDecl))
        }
        //join all function code with double newlines for readability
        val functionsCode = functions.joinToString("\n\n    ")

        //generate the complete Java class with imports
        //import Continuation Java Consumer
        return """
            import java.util.function.Consumer;
            public class $className {
                $functionsCode
            }
        """.trimIndent()
    }

    /**
     * Compiles a single function declaration into Java (CPS form except Java main).
     *
     * @param ctx function declaration parse context
     * @return Java method source
     */
    private fun compileFunctionDeclaration(ctx: MiniKotlinParser.FunctionDeclarationContext): String {
        //extracts function name from ctx and wrap it with safeFunctionName to avoid Java reserved words errors
        val functionName = safeFunctionName(ctx.IDENTIFIER().text)
        //extracts return type from ctx
        val returnType = compileType(ctx.type())
        //extracts parameters from ctx (calls compileParameterList)
        val parameters = compileParameterList(ctx.parameterList())

        if (functionName == "main") {
            val body = compileFunctionBody(ctx.block())
            return """
            public static void main(String[] args) {
                $body
            }
        """.trimIndent()
        }
        //builds function signature with continuation parameter
        val continuationParam = "Consumer<$returnType> __continuation"
        //combine regular parameters with continuation parameter
        val allParams = if (parameters.isEmpty()) {
            //no params, just continuation
            continuationParam
        } else {
            //regular parames add continuation at the end
            "$parameters, $continuationParam"
        }
        //calls compileFunctionBody() to compile the function body
        val body = compileFunctionBody(ctx.block())

        //complete function definition
        return """
        public static void $functionName($allParams) {
            $body
        }
    """.trimIndent()

    }

    /**
     * Compiles the parameter list into a Java parameter signature fragment.
     *
     * @param ctx optional parameter list context
     * @return comma-separated Java parameters or empty string
     */
    private fun compileParameterList(ctx: MiniKotlinParser.ParameterListContext?): String {
        //if no parameters, return empty string
        if (ctx == null) return ""
        //compile each parameter and join with comma
        return ctx.parameter().joinToString(", ") { param ->
            "${compileType(param.type())} ${param.IDENTIFIER().text}"
        }
    }

    /**
     * Maps MiniKotlin types to Java boxed/reference types used by generated code.
     *
     * @param ctx type parse context
     * @return mapped Java type name
     */
    private fun compileType(ctx: MiniKotlinParser.TypeContext): String {
        //map Kotlin types to Java types
        return when {
            ctx.INT_TYPE() != null -> "Integer"
            ctx.STRING_TYPE() != null -> "String"
            ctx.BOOLEAN_TYPE() != null -> "Boolean"
            ctx.UNIT_TYPE() != null -> "Void"
            else -> "Object"
        }
    }

    /**
     * Compiles a block body by chaining statements with continuation-aware generation.
     *
     * @param ctx block parse context
     * @return compiled Java statements
     */
    private fun compileFunctionBody(ctx: MiniKotlinParser.BlockContext): String {
        //get all statements in the block
        val statements = ctx.statement()

        //if no statements return empty string
        if (statements.isEmpty()) {
            return ""
        }
        //else compile statements with continuation chaining
        return compileStatementsWithContinuation(statements, 0)
    }

    /**
     * Recursively compiles statements and threads remaining statements as continuations.
     *
     * @param statements statement list in current block
     * @param index current statement index
     * @return compiled Java code for statements from index onward
     */
    private fun compileStatementsWithContinuation(
        statements: List<MiniKotlinParser.StatementContext>,
        index: Int
    ): String {
        //if index out of bounds return empty string (base case for recursion)
        if (index >= statements.size) {
            return ""
        }

        //get statement at current index and compile remaining recursively
        val stmt = statements[index]
        val remainingStatements = compileStatementsWithContinuation(statements, index + 1)

        return when {
            //if var decl, then check if initializer is a function call to handle CPS chaining
            stmt.variableDeclaration() != null -> {
                val varDecl = stmt.variableDeclaration()
                val varName = varDecl.IDENTIFIER().text
                val varType = compileType(varDecl.type())
                val expr = varDecl.expression()

                //if initializer is a function call pass remaining statements as continuation
                if (expr is MiniKotlinParser.FunctionCallExprContext) {
                    val functionName = safeFunctionName(expr.IDENTIFIER().text)
                    //map each argument to compiled expression
                    val args = expr.argumentList().expression().map { compileExpression(it) }
                    //set counter for unique argument names in lambdas
                    val argName = "arg${argCounter++}"
                    val lambda = if (remainingStatements.isEmpty()) {
                        "($argName) -> {\n                    $varType $varName = $argName;\n                    }"
                    } else {
                        "($argName) -> {\n                        $varType $varName = $argName;\n                        $remainingStatements\n                    }"
                    }
                    //combine original arguments with the lambda as the continuation
                    val argList = (args + lambda).joinToString(", ")
                    return if (functionName == "println") {
                        //use Prelude to call println to avoid conflict with Java sout
                        "Prelude.$functionName($argList);"
                    } else {
                        "$functionName($argList);"
                    }
                } else {
                    //if not a func call just compile the expression normally and assign to variable
                    val expression = compileExpression(expr)
                    val decl = "$varType $varName = $expression;"
                    return if (remainingStatements.isEmpty()) {
                        decl
                    } else {
                        "$decl\n                    $remainingStatements"
                    }
                }
            }
            //if return statement, compile it to invoke the continuation with the return value
            stmt.returnStatement() != null -> {
                compileReturnStatement(stmt.returnStatement())
            }
            //if st`tement
            stmt.ifStatement() != null -> {
                val ifStmt = compileIfStatement(stmt.ifStatement())
                return if (remainingStatements.isEmpty()) {
                    ifStmt
                } else {
                    "$ifStmt\n                    $remainingStatements"
                }
            }
            //while statement
            stmt.whileStatement() != null -> {
                val whileStmt = compileWhileStatement(stmt.whileStatement())
                return if (remainingStatements.isEmpty()) {
                    whileStmt
                } else {
                    "$whileStmt\n                    $remainingStatements"
                }
            }
            //if variable assignment (not declaration), compile the expression and assign to variable
            stmt.variableAssignment() != null -> {
                val varName = stmt.variableAssignment().IDENTIFIER().text
                val expression = compileExpression(stmt.variableAssignment().expression())
                val assignment = "$varName = $expression;"
                return if (remainingStatements.isEmpty()) {
                    assignment
                } else {
                    "$assignment\n                    $remainingStatements"
                }
            }
            //if expression statement compile the expression and add semicolon
            stmt.expression() != null -> {
                val expr = stmt.expression()
                if (expr is MiniKotlinParser.FunctionCallExprContext) {
                    val functionName = safeFunctionName(expr.IDENTIFIER().text)
                    val args = expr.argumentList().expression().map { compileExpression(it) }

                    val argName = "__arg${argCounter++}"
                    val lambda = if (remainingStatements.isEmpty()) {
                        "($argName) -> {\n                    }"
                    } else {
                        "($argName) -> {\n                        $remainingStatements\n                    }"
                    }

                    val argList = (args + lambda).joinToString(", ")
                    return if (functionName == "println") {
                        "Prelude.$functionName($argList);"
                    } else {
                        "$functionName($argList);"
                    }
                } else {
                    val exprStr = "${compileExpression(expr)};"
                    return if (remainingStatements.isEmpty()) {
                        exprStr
                    } else {
                        "$exprStr\n                    $remainingStatements"
                    }
                }
            }

            else -> remainingStatements
        }
    }

    /**
     * Compiles an if/else statement.
     *
     * @param ctx if statement parse context
     * @return compiled Java if/else code
     */
    private fun compileIfStatement(ctx: MiniKotlinParser.IfStatementContext): String {
        //extract condition
        val condition = compileExpression(ctx.expression())
        //compile block body
        val thenBody = compileFunctionBody(ctx.block(0))

        //if has more then 1 condition, compile else body and format with else, otherwise just format if without else
        return if (ctx.block().size > 1) {
            val elseBody = compileFunctionBody(ctx.block(1))
            """if ($condition) {
                $thenBody
            } else {
                $elseBody
            }"""
        } else {
            """if ($condition) {
                $thenBody
            }"""
        }
    }

    /**
     * Compiles a while loop statement.
     *
     * @param ctx while statement parse context
     * @return compiled Java while code
     */
    private fun compileWhileStatement(ctx: MiniKotlinParser.WhileStatementContext): String {
        //extract loop condition and compile body
        val condition = compileExpression(ctx.expression())
        val body = compileFunctionBody(ctx.block())
        return """while ($condition) {
                $body
            }"""
    }

    /**
     * Compiles a return statement to CPS continuation invocation.
     *
     * @param ctx return statement parse context
     * @return compiled Java CPS return code
     */
    private fun compileReturnStatement(ctx: MiniKotlinParser.ReturnStatementContext): String {
        if (ctx.expression() == null) {
            return "__continuation.accept(null);"
        }

        val expr = ctx.expression()
        //check if the expression contains a CPS function call somewhere inside it
        return compileExpressionWithContinuation(expr, "__continuation")
    }

    /**
     * Compiles an expression so its value is passed to a target continuation.
     * Handles direct function calls and nested function-call expressions.
     *
     * @param expr expression parse context
     * @param continuation continuation variable/expression to invoke
     * @return compiled Java CPS expression code
     */
    private fun compileExpressionWithContinuation(
        expr: MiniKotlinParser.ExpressionContext,
        continuation: String
    ): String {
        //if top level is a function call, call it with continuation directly
        if (expr is MiniKotlinParser.FunctionCallExprContext) {
            val functionName = safeFunctionName(expr.IDENTIFIER().text)
            val args = expr.argumentList().expression().map { compileExpression(it) }
            val argList = (args + continuation).joinToString(", ")
            return if (functionName == "println") {
                "Prelude.$functionName($argList);"
            } else {
                "$functionName($argList);"
            }
        }

        //check if the expression contains a nested function call
        val nestedCall = findNestedFunctionCall(expr)
        if (nestedCall != null) {
            //generate: nestedFn(args, (argN) -> { continuation.accept(outerExpr with argN); })
            val argName = "arg${argCounter++}"
            val substituted = compileExpressionWithSubstitution(expr, nestedCall, argName)
            val functionName = safeFunctionName(nestedCall.IDENTIFIER().text)
            val args = nestedCall.argumentList().expression().map { compileExpression(it) }
            val lambda = "($argName) -> {\n    $continuation.accept($substituted);\n}"
            val argList = (args + lambda).joinToString(", ")
            return if (functionName == "println") {
                "Prelude.$functionName($argList);"
            } else {
                "$functionName($argList);"
            }
        }

        //no function call in expression just accept directly
        return "$continuation.accept(${compileExpression(expr)});"
    }

    /**
     * Recompiles an expression replacing a specific nested call with a substitute variable.
     *
     * @param expr expression to recompile
     * @param targetCall nested function call node to substitute
     * @param substituteName replacement variable name
     * @return expression string with substitution applied
     */
    private fun compileExpressionWithSubstitution(
        expr: MiniKotlinParser.ExpressionContext,
        targetCall: MiniKotlinParser.FunctionCallExprContext,
        substituteName: String
    ): String {
        if (expr === targetCall) return substituteName  //if this is the target call replace with substitute name

        return when (expr) {
            is MiniKotlinParser.FunctionCallExprContext -> substituteName //fallback if same structure
            is MiniKotlinParser.MulDivExprContext -> {
                val left = compileExpressionWithSubstitution(expr.expression(0), targetCall, substituteName)
                val right = compileExpressionWithSubstitution(expr.expression(1), targetCall, substituteName)
                //op is operator symbol based on which operator is present in the context
                val op = when {
                    expr.MULT() != null -> "*"
                    expr.DIV() != null -> "/"
                    expr.MOD() != null -> "%"
                    else -> "?"
                }
                "($left $op $right)"
            }
            //if this is an addition or subtraction expression recursively substitute in left and right and format with operator
            is MiniKotlinParser.AddSubExprContext -> {
                val left = compileExpressionWithSubstitution(expr.expression(0), targetCall, substituteName)
                val right = compileExpressionWithSubstitution(expr.expression(1), targetCall, substituteName)
                val op = if (expr.PLUS() != null) "+" else "-"
                "($left $op $right)"
            }

            //if this is a comparison expression recursively substitute in left and right and format with operator
            is MiniKotlinParser.ComparisonExprContext -> {
                val left = compileExpressionWithSubstitution(expr.expression(0), targetCall, substituteName)
                val right = compileExpressionWithSubstitution(expr.expression(1), targetCall, substituteName)
                val op = when {
                    expr.LT() != null -> "<"; expr.GT() != null -> ">"
                    expr.LE() != null -> "<="; expr.GE() != null -> ">="
                    else -> "?"
                }
                "($left $op $right)"
            }
            //else if this is an equality expression recursively substitute in left and right and format with operator
            else -> compileExpression(expr)
        }
    }

    /**
     * Finds the first nested function call inside an expression tree.
     *
     * @param expr expression parse context
     * @return nested function call context, or null if none
     */
    private fun findNestedFunctionCall(expr: MiniKotlinParser.ExpressionContext): MiniKotlinParser.FunctionCallExprContext? {
        //go through each context expression type
        return when (expr) {
            is MiniKotlinParser.FunctionCallExprContext -> expr
            is MiniKotlinParser.MulDivExprContext -> {
                findNestedFunctionCall(expr.expression(0))
                    ?: findNestedFunctionCall(expr.expression(1))
            }

            is MiniKotlinParser.AddSubExprContext -> {
                findNestedFunctionCall(expr.expression(0))
                    ?: findNestedFunctionCall(expr.expression(1))
            }

            is MiniKotlinParser.ComparisonExprContext -> {
                findNestedFunctionCall(expr.expression(0))
                    ?: findNestedFunctionCall(expr.expression(1))
            }

            is MiniKotlinParser.EqualityExprContext -> {
                findNestedFunctionCall(expr.expression(0))
                    ?: findNestedFunctionCall(expr.expression(1))
            }

            is MiniKotlinParser.AndExprContext -> {
                findNestedFunctionCall(expr.expression(0))
                    ?: findNestedFunctionCall(expr.expression(1))
            }

            is MiniKotlinParser.OrExprContext -> {
                findNestedFunctionCall(expr.expression(0))
                    ?: findNestedFunctionCall(expr.expression(1))
            }

            is MiniKotlinParser.NotExprContext -> findNestedFunctionCall(expr.expression())
            is MiniKotlinParser.PrimaryExprContext -> null
            else -> null
        }
    }

    /**
     * Compiles any expression node into Java expression text.
     *
     * @param ctx expression parse context
     * @return compiled Java expression
     */
    private fun compileExpression(ctx: MiniKotlinParser.ExpressionContext): String {
        //extract the type from the context and compile
        return when (ctx) {
            is MiniKotlinParser.FunctionCallExprContext -> compileFunctionCall(ctx)
            is MiniKotlinParser.PrimaryExprContext -> compilePrimary(ctx.primary())
            is MiniKotlinParser.NotExprContext -> "!(${compileExpression(ctx.expression())})"
            is MiniKotlinParser.MulDivExprContext -> {
                val left = compileExpression(ctx.expression(0))
                val right = compileExpression(ctx.expression(1))
                val op = when {
                    ctx.MULT() != null -> "*"
                    ctx.DIV() != null -> "/"
                    ctx.MOD() != null -> "%"
                    else -> "?"
                }
                "($left $op $right)"
            }

            is MiniKotlinParser.AddSubExprContext -> {
                val left = compileExpression(ctx.expression(0))
                val right = compileExpression(ctx.expression(1))
                val op = if (ctx.PLUS() != null) "+" else "-"
                "($left $op $right)"
            }

            is MiniKotlinParser.NegateExprContext -> "-(${compileExpression(ctx.expression())})"

            is MiniKotlinParser.ComparisonExprContext -> {
                val left = compileExpression(ctx.expression(0))
                val right = compileExpression(ctx.expression(1))
                val op = when {
                    ctx.LT() != null -> "<"
                    ctx.GT() != null -> ">"
                    ctx.LE() != null -> "<="
                    ctx.GE() != null -> ">="
                    else -> "?"
                }
                "($left $op $right)"
            }

            is MiniKotlinParser.EqualityExprContext -> {
                val left = compileExpression(ctx.expression(0))
                val right = compileExpression(ctx.expression(1))
                val op = if (ctx.EQ() != null) "==" else "!="
                "($left $op $right)"
            }

            is MiniKotlinParser.AndExprContext -> {
                val left = compileExpression(ctx.expression(0))
                val right = compileExpression(ctx.expression(1))
                "($left && $right)"
            }

            is MiniKotlinParser.OrExprContext -> {
                val left = compileExpression(ctx.expression(0))
                val right = compileExpression(ctx.expression(1))
                "($left || $right)"
            }

            else -> "null"
        }
    }

    /**
     * Compiles a function call expression in CPS style.
     *
     * @param ctx function call parse context
     * @return compiled Java function call
     */
    private fun compileFunctionCall(ctx: MiniKotlinParser.FunctionCallExprContext): String {
        val functionName = safeFunctionName(ctx.IDENTIFIER().text)
        //compile each argument expression
        val arguments = ctx.argumentList().expression().map { compileExpression(it) }
        //return print or reg function call
        return if (functionName == "println") {
            val argList = (arguments + "__continuation").joinToString(", ")
            "Prelude.$functionName($argList);"
        } else {
            val argList = (arguments + "__continuation").joinToString(", ")
            "$functionName($argList);"
        }
    }

    /**
     * Compiles primary expressions (literals, identifiers, parenthesized expressions).
     *
     * @param ctx primary parse context
     * @return compiled Java primary expression
     */
    private fun compilePrimary(ctx: MiniKotlinParser.PrimaryContext): String {
        //compile primary expressions based on their type
        return when (ctx) {
            is MiniKotlinParser.ParenExprContext -> "(${compileExpression(ctx.expression())})"
            is MiniKotlinParser.IntLiteralContext -> ctx.INTEGER_LITERAL().text
            is MiniKotlinParser.StringLiteralContext -> ctx.STRING_LITERAL().text
            is MiniKotlinParser.BoolLiteralContext -> ctx.BOOLEAN_LITERAL().text
            is MiniKotlinParser.IdentifierExprContext -> ctx.IDENTIFIER().text
            else -> "null"
        }
    }
}