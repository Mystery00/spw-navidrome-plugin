package vip.mystery0.spw.navidrome.ui

import java.lang.classfile.ClassFile
import java.lang.classfile.ClassModel
import java.lang.classfile.constantpool.ClassEntry
import java.lang.classfile.constantpool.FieldRefEntry
import java.lang.classfile.constantpool.MemberRefEntry
import java.lang.classfile.constantpool.MethodTypeEntry
import java.lang.classfile.constantpool.NameAndTypeEntry
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile
import vip.mystery0.spw.navidrome.AppSession

/** 从产品字节码逐条核对调用目标与完整 JVM 描述符，避免测试依赖遮蔽实际宿主。 */
internal object HostUiLinks {
    private val groups =
        mapOf(
            "Compose/AndroidX" to listOf("androidx/"),
            "Workshop" to listOf("com/xuncorp/spw/workshop/"),
            "Skia/Skiko" to listOf("org/jetbrains/skia/", "org/jetbrains/skiko/"),
            "ImageIO" to listOf("javax/imageio/"),
            "Coroutines" to listOf("kotlinx/coroutines/"),
        )

    private data class Reference(
        val owner: String,
        val name: String,
        val descriptor: String,
        val field: Boolean,
    )

    fun verify(host: Path, packages: List<Path>) {
        val roots = packages.ifEmpty {
            listOf(AppSession::class.java, NativeUiHost::class.java)
                .map {
                    Path.of(it.protectionDomain.codeSource.location.toURI())
                }
                .distinct()
        }
        val refs = mutableSetOf<Reference>()
        val types = mutableSetOf<String>()
        val descriptors = Regex("L([^;]+);")
        fun group(owner: String) =
            groups.entries.firstOrNull { (_, prefixes) -> prefixes.any(owner::startsWith) }?.key
        fun inspectDescriptor(desc: String) {
            for (match in descriptors.findAll(desc)) {
                val type = match.groupValues[1]
                if (group(type) != null) types.add(type)
            }
        }
        fun inspect(bytes: ByteArray) {
            val model = ClassFile.of().parse(bytes)
            model.fields().forEach { inspectDescriptor(it.fieldType().stringValue()) }
            model.methods().forEach { inspectDescriptor(it.methodType().stringValue()) }
            for (entry in model.constantPool()) {
                if (entry is NameAndTypeEntry) inspectDescriptor(entry.type().stringValue())
                if (entry is MethodTypeEntry) inspectDescriptor(entry.descriptor().stringValue())
                if (entry is ClassEntry) {
                    val owner = entry.asInternalName()
                    if (group(owner) != null) types.add(owner)
                    if (owner.startsWith("[")) inspectDescriptor(owner)
                }
                if (entry is MemberRefEntry) {
                    val owner = entry.owner().asInternalName()
                    val desc = entry.type().stringValue()
                    if (group(owner) != null) {
                        refs.add(
                            Reference(
                                owner,
                                entry.name().stringValue(),
                                desc,
                                entry is FieldRefEntry,
                            ),
                        )
                    }
                }
            }
        }

        for (root in roots) {
            if (Files.isDirectory(root)) {
                Files.walk(root).use { stream ->
                    stream
                        .filter { it.toString().endsWith(".class") }
                        .forEach { inspect(Files.readAllBytes(it)) }
                }
            } else {
                ZipFile(root.toFile()).use { artifact ->
                    artifact
                        .entries()
                        .asSequence()
                        .filter { it.name.startsWith("classes/") && it.name.endsWith(".class") }
                        .forEach {
                            artifact.getInputStream(it).use { input ->
                                inspect(input.readAllBytes())
                            }
                        }
                }
            }
        }

        val missing = sortedSetOf<String>()
        ZipFile(host.toFile()).use { zip ->
            val models = mutableMapOf<String, ClassModel?>()
            fun model(name: String): ClassModel? {
                if (name !in models) {
                    val path = "$name.class"
                    val input =
                        zip.getEntry(path)?.let(zip::getInputStream)
                            ?: ClassLoader.getPlatformClassLoader().getResourceAsStream(path)
                    models[name] = input?.use { ClassFile.of().parse(it.readAllBytes()) }
                }
                return models[name]
            }
            fun resolves(owner: String, ref: Reference, visited: MutableSet<String>): Boolean {
                if (!visited.add(owner)) return false
                val type = model(owner) ?: return false
                if (ref.field) {
                    if (
                        type.fields().any {
                            it.fieldName().equalsString(ref.name) &&
                                it.fieldType().equalsString(ref.descriptor)
                        }
                    )
                        return true
                } else {
                    if (
                        type.methods().any {
                            it.methodName().equalsString(ref.name) &&
                                it.methodType().equalsString(ref.descriptor)
                        }
                    )
                        return true
                    if (ref.name == "<init>") return false
                }
                return type.interfaces().any { resolves(it.asInternalName(), ref, visited) } ||
                    type
                        .superclass()
                        .map { resolves(it.asInternalName(), ref, visited) }
                        .orElse(false)
            }
            types.filter { model(it) == null }.forEach(missing::add)
            refs
                .filterNot { resolves(it.owner, it, mutableSetOf()) }
                .forEach { missing.add("${it.owner}.${it.name}${it.descriptor}") }
        }
        check(refs.isNotEmpty()) { "No plugin UI references inspected" }
        for ((label, prefixes) in groups) {
            val count = refs.count { ref -> prefixes.any(ref.owner::startsWith) }
            println("ABI $label references=$count")
        }
        val features =
            listOf(
                "LazyVerticalGrid",
                "LazyRow",
                "Canvas",
                "hoverable",
                "makeFromEncoded",
                "toComposeImageBitmap",
            )
        for (feature in features) {
            val matched = refs.filter { it.name.substringBefore('$') == feature }
            check(matched.isNotEmpty()) { "No product call found for $feature" }
            println("ABI $feature: " + matched.joinToString { "${it.owner}.${it.name}" })
        }
        println("ABI types=${types.size} memberReferences=${refs.size} unresolved=${missing.size}")
        check(missing.isEmpty()) { missing.joinToString("\n") }
    }
}
