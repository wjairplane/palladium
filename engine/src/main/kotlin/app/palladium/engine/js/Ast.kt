package app.palladium.engine.js

sealed class Node {
    var line = 0; var col = 0; var start = 0; var end = 0
    /** [ConstFold]'s answer for this node, kept here so a deep operator chain is evaluated once: null = not asked yet, [ConstFold.NONE] = not a constant. */
    @JvmField var folded: Any? = null
}

// ---------------- expressions
class Ident(val name: String) : Node() {
    /** Set by [Analyzer] when this identifier is written (assignment, update, declarator, loop or destructuring target): what [VarInfo.writes] counts. */
    @JvmField var isWrite = false
}
class NumLit(val value: Double) : Node()
class BigIntLit(val value: java.math.BigInteger) : Node()
class StrLit(val value: String) : Node()
class BoolLit(val value: Boolean) : Node()
class NullLit : Node()
class ThisExpr : Node()
class SuperExpr : Node()
class RegexLit(val pattern: String, val flags: String) : Node()
class TemplateLit(val cooked: List<String?>, val raw: List<String>, val exprs: List<Node>) : Node()
class TaggedTemplate(val tag: Node, val quasi: TemplateLit) : Node()
class ArrayLit(val elements: List<Node?>) : Node() { var commaAfterSpread = false }
class PropNode(val kind: String, val key: Node, val computed: Boolean, val value: Node?, val shorthand: Boolean = false) : Node()  // kind: init|get|set|method|spread|proto
class ObjectLit(val props: List<PropNode>) : Node() { var commaAfterSpread = false }
class FuncNode(
    var name: String?, val params: List<Node>, val body: List<Node>, val exprBody: Node?,
    val isArrow: Boolean, val isAsync: Boolean, val isGenerator: Boolean, var strict: Boolean,
    var kind: String = "normal", // normal | method | getter | setter | constructor | derivedConstructor | classField
    var source: String = "",
    /** Where the function's text is in the program's source (-1: [source] holds it): the compiled code keeps the range, not a copy (copies of nested functions were a large share of a big bundle's heap). */
    var srcStart: Int = -1, var srcEnd: Int = -1,
) : Node() {
    var hasSimpleParams = params.all { it is Ident }
    var usesArguments = false; var usesThis = false; var hasDirectEval = false; var usesSuper = false
    var scope: ScopeInfo? = null
    var paramScope: ScopeInfo? = null
    var isExpression = false
    /** [name] was inferred (`x = function () {}`, `{ x: function () {} }`): it names the function but binds nothing inside it. */
    var nameInferred = false
    var fields: List<ClassMember> = emptyList()   // instance fields initialized in constructor
    var classNode: ClassNode? = null
    var registerCount = 0
}
class FuncExpr(val fn: FuncNode) : Node()
class ClassMember(val kind: String, val key: Node, val computed: Boolean, val isStatic: Boolean, val value: Node?, val isPrivate: Boolean) : Node() // kind: method|get|set|field|static-block
class ClassNode(val name: String?, val superClass: Node?, val members: List<ClassMember>) : Node() { var scope: ScopeInfo? = null; var ctor: FuncNode? = null; var ctorName: String? = null; var srcStart = -1; var srcEnd = -1 }
class ClassExpr(val cls: ClassNode) : Node()
class Unary(val op: String, val arg: Node) : Node()
class Update(val op: String, val prefix: Boolean, val arg: Node) : Node()
class Binary(val op: String, val left: Node, val right: Node) : Node()
class Logical(val op: String, val left: Node, val right: Node) : Node()
class Assign(val op: String, val target: Node, val value: Node) : Node()
class Cond(val test: Node, val cons: Node, val alt: Node) : Node()
class Call(val callee: Node, val args: List<Node>, val optional: Boolean) : Node()
class New(val callee: Node, val args: List<Node>) : Node()
class Member(val obj: Node, val prop: Node, val computed: Boolean, val optional: Boolean) : Node()   // prop is Ident for non-computed
class PrivateName(val name: String) : Node()
class PrivateIn(val name: String, val right: Node) : Node()
class OptChain(val expr: Node) : Node()
class Seq(val exprs: List<Node>) : Node()
class Spread(val arg: Node) : Node()
class Yield(val arg: Node?, val delegate: Boolean) : Node()
class Await(val arg: Node) : Node()
class MetaProp(val meta: String, val prop: String) : Node()
class ImportCall(val source: Node) : Node()

// ---------------- patterns
class ArrayPattern(val elements: List<Node?>, val rest: Node?) : Node()
class PatProp(val key: Node, val computed: Boolean, val value: Node) : Node()
class ObjectPattern(val props: List<PatProp>, val rest: Node?) : Node()
class AssignPattern(val target: Node, val default: Node) : Node()

// ---------------- statements
class Declarator(val target: Node, val init: Node?) : Node()
class VarDecl(val kind: String, val decls: List<Declarator>) : Node()
class FuncDecl(val fn: FuncNode) : Node()
class ClassDecl(val cls: ClassNode) : Node()
class Return(val arg: Node?) : Node()
class If(val test: Node, val cons: Node, val alt: Node?) : Node()
class For(val init: Node?, val test: Node?, val update: Node?, val body: Node) : Node() { var scope: ScopeInfo? = null }
class ForIn(val left: Node, val right: Node, val body: Node) : Node() { var scope: ScopeInfo? = null }
class ForOf(val left: Node, val right: Node, val body: Node, val isAwait: Boolean) : Node() { var scope: ScopeInfo? = null }
class While(val test: Node, val body: Node) : Node()
class DoWhile(val body: Node, val test: Node) : Node()
class Break(val label: String?) : Node()
class Continue(val label: String?) : Node()
class Throw(val arg: Node) : Node()
class Try(val block: Block, val param: Node?, val handler: Block?, val finalizer: Block?) : Node() { var catchScope: ScopeInfo? = null }
class SwitchCase(val test: Node?, val body: List<Node>) : Node()
class Switch(val disc: Node, val cases: List<SwitchCase>) : Node() { var scope: ScopeInfo? = null }
class Labeled(val label: String, val body: Node) : Node()
class Block(val body: List<Node>) : Node() { var scope: ScopeInfo? = null }
class ExprStmt(val expr: Node) : Node()
class Empty : Node()
class Debugger : Node()
class With(val obj: Node, val body: Node) : Node()

class ImportSpec(val imported: String, val local: String) : Node()   // imported "*" for namespace, "default" for default
class ImportDecl(val source: String, val specs: List<ImportSpec>, val attrType: String? = null) : Node()
class ExportSpec(val local: String, val exported: String) : Node()
class ExportNamed(val decl: Node?, val specs: List<ExportSpec>, val source: String?, val attrType: String? = null) : Node()
class ExportDefault(val expr: Node) : Node()       // expr may be FuncDecl/ClassDecl (named or anonymous) or expression
class ExportAll(val source: String, val exported: String?, val attrType: String? = null) : Node()

class Program(val body: List<Node>, val isModule: Boolean, val strict: Boolean, val source: String) : Node() { var scope: ScopeInfo? = null; var topLevelAwait = false }
