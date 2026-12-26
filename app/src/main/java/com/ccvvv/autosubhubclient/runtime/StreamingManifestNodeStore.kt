package com.ccvvv.autosubhubclient.runtime

import android.util.JsonReader
import android.util.JsonToken
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.util.LinkedHashMap

/** Keeps only node name/id/order in memory; complete manifest node JSON is disk-backed. */
internal class StreamingManifestNodeStore private constructor(
    val metadata: JSONObject,
    private val dataFile: File,
    private val offsets: List<Pair<Long, Int>>,
    val names: List<String>,
    val nodeIds: List<String>,
) : AutoCloseable {
    fun length(): Int = offsets.size
    fun nodeName(index: Int): String = names[index]
    fun nodeId(index: Int): String = nodeIds[index]
    fun getJSONObject(index: Int): JSONObject {
        val (offset, length) = offsets[index]
        val bytes = ByteArray(length)
        RandomAccessFile(dataFile, "r").use { file -> file.seek(offset); file.readFully(bytes) }
        return JSONObject(String(bytes, Charsets.UTF_8))
    }
    fun subsetManifest(indexes: Iterable<Int>): JSONObject {
        val result = JSONObject(metadata.toString())
        val nodes = JSONArray()
        indexes.forEach { nodes.put(getJSONObject(it)) }
        result.put("nodes", nodes)
        return result
    }
    override fun close() { dataFile.delete() }

    companion object {
        fun parse(source: File, workDir: File, onCount: (Int) -> Unit = {}): StreamingManifestNodeStore {
            check(workDir.mkdirs() || workDir.isDirectory) { "无法创建 Manifest 临时目录" }
            val data = File(workDir, "manifest-nodes-${System.nanoTime()}.jsonl")
            val offsets = ArrayList<Pair<Long, Int>>()
            val names = ArrayList<String>()
            val ids = ArrayList<String>()
            val nameSet = HashSet<String>()
            val idSet = HashSet<String>()
            val metadata = JSONObject()
            RandomAccessFile(data, "rw").use { output ->
                JsonReader(InputStreamReader(source.inputStream(), Charsets.UTF_8)).use { reader ->
                    reader.isLenient = false
                    reader.beginObject()
                    while (reader.hasNext()) {
                        val key = reader.nextName()
                        if (key == "nodes") {
                            reader.beginArray()
                            while (reader.hasNext()) {
                                val node = readValue(reader) as? JSONObject ?: error("Manifest nodes 项不是 JSON 对象")
                                val name = node.optString("name").trim()
                                val id = node.optString("node_id").trim()
                                require(name.isNotEmpty() && id.isNotEmpty()) { "Manifest 节点缺少 name/node_id" }
                                require(nameSet.add(name)) { "Manifest 节点名称重复：$name" }
                                require(idSet.add(id)) { "Manifest node_id 重复：$id" }
                                val bytes = node.toString().toByteArray(Charsets.UTF_8)
                                offsets.add(output.filePointer to bytes.size)
                                output.write(bytes)
                                names.add(name)
                                ids.add(id)
                                if (names.size % 500 == 0) onCount(names.size)
                            }
                            reader.endArray()
                        } else {
                            metadata.put(key, readValue(reader))
                        }
                    }
                    reader.endObject()
                }
            }
            require(offsets.isNotEmpty()) { "Manifest nodes 为空" }
            onCount(offsets.size)
            return StreamingManifestNodeStore(metadata, data, offsets, names, ids)
        }

        private fun readValue(reader: JsonReader): Any? = when (reader.peek()) {
            JsonToken.BEGIN_OBJECT -> JSONObject().also { obj ->
                reader.beginObject()
                while (reader.hasNext()) obj.put(reader.nextName(), readValue(reader))
                reader.endObject()
            }
            JsonToken.BEGIN_ARRAY -> JSONArray().also { array ->
                reader.beginArray()
                while (reader.hasNext()) array.put(readValue(reader))
                reader.endArray()
            }
            JsonToken.STRING -> reader.nextString()
            JsonToken.NUMBER -> reader.nextString().let { value -> value.toLongOrNull() ?: value.toDoubleOrNull() ?: value }
            JsonToken.BOOLEAN -> reader.nextBoolean()
            JsonToken.NULL -> { reader.nextNull(); JSONObject.NULL }
            else -> error("Manifest JSON token 不受支持：${reader.peek()}")
        }
    }
}
