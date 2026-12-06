# Palladium release rules (R8, proguard-android-optimize.txt is applied first).
#
# The engine and the app do NOT use reflection to find Kotlin members by name: JS built-ins and DOM bindings are Kotlin lambdas
# registered with string names (method(proto, "valueOf", 0) { ... }), never looked up by Class/Method/Field names; there is no
# Class.forName, ServiceLoader, enum valueOf from text, Parcelable/Serializable, or JSON-to-class mapping (org.json is read key by key).
# Classes named in AndroidManifest.xml (MainActivity, SelfTestProvider) are kept by the rules AGP generates from the manifest.
# The self-test plan is parsed by our own JSON reader into plain maps. So almost nothing needs keeping:

# 1. Resources read through the class loader: Class.getResourceAsStream("/app/palladium/....js" and the Brotli dictionary).
#    R8 keeps non-class resources of the engine jar as they are (no -adaptresourcefilenames), so these need no rule; this line is documentation.
#    (If someone adds -adaptresourcefilenames, keep app/palladium/**.)

# 2. Exceptions are reported by class name (e.javaClass.simpleName in messages, the crash dialog): keep the engine's own exception
#    names readable for users and bug reports. Stack traces are mapped with the release's mapping.txt.
-keepnames class app.palladium.engine.** extends java.lang.Throwable

# Readable crash stack traces in the local crash report (line numbers kept, source file names hidden).
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
