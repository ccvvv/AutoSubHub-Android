package com.ccvvv.autosubhubclient.runtime

import org.json.JSONArray
import org.json.JSONObject
import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import org.yaml.snakeyaml.nodes.NodeId
import org.yaml.snakeyaml.nodes.ScalarNode
import org.yaml.snakeyaml.nodes.Tag
import org.yaml.snakeyaml.resolver.Resolver
import org.yaml.snakeyaml.events.AliasEvent
import org.yaml.snakeyaml.events.DocumentStartEvent
import org.yaml.snakeyaml.events.DocumentEndEvent
import org.yaml.snakeyaml.events.StreamEndEvent
import org.yaml.snakeyaml.events.MappingEndEvent
import org.yaml.snakeyaml.events.MappingStartEvent
import org.yaml.snakeyaml.events.ScalarEvent
import org.yaml.snakeyaml.events.SequenceEndEvent
import org.yaml.snakeyaml.events.SequenceStartEvent
import org.yaml.snakeyaml.events.StreamStartEvent
import java.io.File
import java.io.RandomAccessFile
import java.util.LinkedHashMap

/** Reads the top-level proxies sequence as YAML events and stores each proxy as one disk record. */
internal class StreamingClashProxyStore private constructor(
    val rootFields: Map<Any?, Any?>,
    private val dataFile: File,
    private val offsets: Map<String, Pair<Long, Int>>,
    val dependencyByName: Map<String, String>,
    val orderedNames: List<String>,
) : AutoCloseable {
    fun containsName(name: String): Boolean = offsets.containsKey(name)

    fun readProxy(name: String): Map<*, *> {
        val (offset, length) = offsets[name] ?: error("临时节点文件找不到代理：$name")
        val bytes = ByteArray(length)
        RandomAccessFile(dataFile, "r").use { file -> file.seek(offset); file.readFully(bytes) }
        val value = JSONObject(String(bytes, Charsets.UTF_8))
        return jsonObjectToMap(value)
    }

    fun dumpBatchYaml(names: List<String>): ByteArray {
        val root = LinkedHashMap<Any?, Any?>()
        rootFields.forEach { (key, value) -> root[key] = value }
        root["proxies"] = names.map { readProxy(it) }
        return Yaml().dump(root).toByteArray(Charsets.UTF_8)
    }

    override fun close() { dataFile.delete() }

    companion object {
        fun parse(source: File, workDir: File, onCount: (Int) -> Unit = {}): StreamingClashProxyStore {
            check(workDir.mkdirs() || workDir.isDirectory) { "无法创建 YAML 临时目录" }
            val data = File(workDir, "proxies-${System.nanoTime()}.jsonl")
            val offsets = LinkedHashMap<String, Pair<Long, Int>>()
            val dependencies = LinkedHashMap<String, String>()
            val names = ArrayList<String>()
            val root = LinkedHashMap<Any?, Any?>()
            var sawProxies = false
            val options = LoaderOptions().apply { maxAliasesForCollections = 50; codePointLimit = 64 * 1024 * 1024; setAllowDuplicateKeys(false) }
            try {
            RandomAccessFile(data, "rw").use { output ->
                source.reader(Charsets.UTF_8).use { reader ->
                    val scalarConstructor = EventScalarConstructor(options)
                    val events = Yaml(options).parse(reader).iterator()
                    fun next() = if (events.hasNext()) events.next() else error("YAML 事件流意外结束")
                    val first = next()
                    require(first is StreamStartEvent) { "候选 YAML 缺少 StreamStart" }
                    require(next() is DocumentStartEvent) { "候选 YAML 缺少 DocumentStart" }
                    require(next() is MappingStartEvent) { "候选 YAML 根节点不是映射" }
                    while (true) {
                        val keyEvent = next()
                        if (keyEvent is MappingEndEvent) break
                        val key = (keyEvent as? ScalarEvent)?.value ?: error("YAML 根节点只支持标量键")
                        val valueStart = next()
                        if (key == "proxies") {
                            require(!sawProxies) { "候选 YAML proxies 键重复" }
                            sawProxies = true
                            require(valueStart is SequenceStartEvent) { "候选 YAML proxies 不是序列" }
                            while (true) {
                                val event = next()
                                if (event is SequenceEndEvent) break
                                val proxy = readNode(event, ::next, scalarConstructor) as? Map<*, *> ?: error("proxies 项不是映射")
                                val name = proxy["name"]?.toString()?.trim().orEmpty()
                                require(name.isNotEmpty()) { "代理节点缺少 name" }
                                require(!offsets.containsKey(name)) { "候选 YAML 节点名称重复：$name" }
                                val json = mapToJson(proxy).toString().toByteArray(Charsets.UTF_8)
                                val offset = output.filePointer
                                output.write(json)
                                offsets[name] = offset to json.size
                                dependencies[name] = proxy["dialer-proxy"]?.toString()?.trim().orEmpty()
                                names.add(name)
                                if (names.size % 500 == 0) onCount(names.size)
                            }
                        } else {
                            require(!root.containsKey(key)) { "候选 YAML 根键重复：$key" }
                            root[key] = readNode(valueStart, ::next, scalarConstructor)
                        }
                    }
                    require(sawProxies && names.isNotEmpty()) { "候选 YAML proxies 为空或缺失" }
                    require(next() is DocumentEndEvent) { "候选 YAML 文档未正常结束" }
                    require(next() is StreamEndEvent && !events.hasNext()) { "候选 YAML 包含多个文档或尾随内容" }
                }
            }
            } catch (_: AliasEventEncountered) {
                // Preserve legacy SnakeYAML anchor/alias/merge semantics for this uncommon input.
                // Alias-free subscriptions continue through the disk-backed event parser.
                data.delete()
                offsets.clear()
                dependencies.clear()
                names.clear()
                root.clear()
                parseAliasedSource(source, data, options, root, offsets, dependencies, names, onCount)
            }
            onCount(names.size)
            return StreamingClashProxyStore(root, data, offsets, dependencies, names)
        }

        private class AliasEventEncountered : RuntimeException()

        private class EventScalarConstructor(options: LoaderOptions) : SafeConstructor(options) {
            private val resolver = Resolver()
            fun construct(event: ScalarEvent): Any? {
                val explicitTag = event.tag
                val tag = if (!explicitTag.isNullOrBlank() && explicitTag != "!") Tag(explicitTag)
                    else resolver.resolve(NodeId.scalar, event.value, event.implicit.canOmitTagInPlainScalar())
                if (tag == Tag.MERGE || tag == Tag.VALUE) return event.value
                val node = ScalarNode(tag, event.value, event.startMark, event.endMark,
                    event.scalarStyle ?: DumperOptions.ScalarStyle.PLAIN)
                val constructor = yamlConstructors[tag] ?: yamlConstructors[null]
                    ?: error("YAML 标量类型不受支持：$tag")
                return constructor.construct(node)
            }
        }

        private fun parseAliasedSource(
            source: File, data: File, options: LoaderOptions,
            root: MutableMap<Any?, Any?>,
            offsets: MutableMap<String, Pair<Long, Int>>,
            dependencies: MutableMap<String, String>,
            names: MutableList<String>, onCount: (Int) -> Unit
        ) {
            val yamlRoot = source.reader(Charsets.UTF_8).use { reader ->
                Yaml(SafeConstructor(options)).load<Any?>(reader) as? Map<*, *>
            } ?: error("候选 YAML 根节点不是映射")
            val proxies = yamlRoot["proxies"] as? List<*> ?: error("候选 YAML 缺少 proxies 列表")
            yamlRoot.forEach { (key, value) -> if (key != "proxies") root[key] = value }
            RandomAccessFile(data, "rw").use { output ->
                proxies.forEachIndexed { index, item ->
                    val proxy = item as? Map<*, *> ?: error("proxies[$index] 不是映射")
                    val name = proxy["name"]?.toString()?.trim().orEmpty()
                    require(name.isNotEmpty()) { "代理节点缺少 name" }
                    require(!offsets.containsKey(name)) { "候选 YAML 节点名称重复：$name" }
                    val json = mapToJson(proxy).toString().toByteArray(Charsets.UTF_8)
                    val offset = output.filePointer
                    output.write(json)
                    offsets[name] = offset to json.size
                    dependencies[name] = proxy["dialer-proxy"]?.toString()?.trim().orEmpty()
                    names.add(name)
                    if (names.size % 500 == 0) onCount(names.size)
                }
            }
        }

        private fun readNode(first: org.yaml.snakeyaml.events.Event, next: () -> org.yaml.snakeyaml.events.Event,
            scalarConstructor: EventScalarConstructor): Any? = when (first) {
            is ScalarEvent -> scalarConstructor.construct(first)
            is SequenceStartEvent -> buildList { while (true) { val event = next(); if (event is SequenceEndEvent) break; add(readNode(event, next, scalarConstructor)) } }
            is MappingStartEvent -> LinkedHashMap<Any?, Any?>().apply {
                while (true) {
                    val key = next()
                    if (key is MappingEndEvent) break
                    val k = readNode(key, next, scalarConstructor)
                    require(!containsKey(k)) { "候选 YAML 映射键重复：$k" }
                    put(k, readNode(next(), next, scalarConstructor))
                }
            }
            is AliasEvent -> throw AliasEventEncountered()
            else -> error("候选 YAML 出现不支持的事件：${first.javaClass.simpleName}")
        }

        private fun mapToJson(map: Map<*, *>): JSONObject {
            val result = JSONObject()
            map.forEach { (key, value) -> if (key != null) result.put(key.toString(), toJson(value)) }
            return result
        }
        private fun toJson(value: Any?): Any? = when (value) {
            null -> JSONObject.NULL
            is Map<*, *> -> mapToJson(value)
            is Iterable<*> -> JSONArray().also { array -> value.forEach { array.put(toJson(it)) } }
            else -> value
        }
        private fun jsonObjectToMap(value: JSONObject): Map<String, Any?> {
            val result = LinkedHashMap<String, Any?>()
            val keys = value.keys()
            while (keys.hasNext()) { val key = keys.next(); result[key] = fromJson(value.get(key)) }
            return result
        }
        private fun fromJson(value: Any?): Any? = when (value) {
            is JSONObject -> jsonObjectToMap(value)
            is JSONArray -> (0 until value.length()).map { fromJson(value.get(it)) }
            JSONObject.NULL -> null
            else -> value
        }
    }
}
