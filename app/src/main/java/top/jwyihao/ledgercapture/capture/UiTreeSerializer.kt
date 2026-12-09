package top.jwyihao.ledgercapture.capture

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Lossless serializer converting either live Android AccessibilityNodeInfo trees or
 * `uiautomator dump` XML into structured JSON trees for server-side order parsing.
 */
object UiTreeSerializer {

    data class SerializedUiTree(
        val appPackage: String,
        val json: String,
        val nodeCount: Int,
    )

    fun fromAccessibilityNode(root: AccessibilityNodeInfo): SerializedUiTree {
        var count = 0
        var topPkg = root.packageName?.toString().orEmpty()

        fun walk(node: AccessibilityNodeInfo, depth: Int): JsonObject {
            require(depth <= MAX_DEPTH) { "UI tree depth limit exceeded" }
            count++
            val pkg = node.packageName?.toString().orEmpty()
            require(pkg.isBlank() || topPkg.isBlank() || pkg == topPkg) { "UI tree mixed packages" }
            if (topPkg.isEmpty() && pkg.isNotEmpty()) topPkg = pkg

            val rect = Rect()
            node.getBoundsInScreen(rect)

            val obj = JsonObject().apply {
                addProperty("cls", node.className?.toString().orEmpty())
                if (pkg.isNotEmpty()) addProperty("pkg", pkg)
                node.text?.toString()?.takeIf { it.isNotEmpty() }?.let { addProperty("text", it) }
                node.contentDescription?.toString()?.takeIf { it.isNotEmpty() }?.let { addProperty("desc", it) }
                node.viewIdResourceName?.takeIf { it.isNotEmpty() }?.let { addProperty("res_id", it) }
                addProperty("bounds", "[${rect.left},${rect.top}][${rect.right},${rect.bottom}]")
                if (node.isClickable) addProperty("clickable", true)
            }

            if (node.childCount > 0) {
                val children = JsonArray()
                for (i in 0 until node.childCount) {
                    val child = requireNotNull(node.getChild(i)) { "UI tree changed during capture" }
                    try {
                        children.add(walk(child, depth + 1))
                    } finally {
                        @Suppress("DEPRECATION")
                        child.recycle()
                    }
                }
                if (children.size() > 0) {
                    obj.add("children", children)
                }
            }
            return obj
        }

        val tree = walk(root, 0)
        val rootJson = JsonObject().apply {
            addProperty("format", "accessibility_tree_v1")
            addProperty("package_name", topPkg)
            add("root", tree)
            addProperty("node_count", count)
        }
        return SerializedUiTree(
            appPackage = topPkg.ifBlank { "unknown" },
            json = rootJson.toString(),
            nodeCount = count,
        )
    }

    fun fromUiAutomatorXml(rawOutput: String): SerializedUiTree {
        val xmlStart = rawOutput.indexOf("<?xml").takeIf { it >= 0 }
            ?: rawOutput.indexOf("<hierarchy").takeIf { it >= 0 }
            ?: throw IllegalArgumentException("uiautomator dump did not contain XML hierarchy")
        val xmlEndTag = "</hierarchy>"
        val xmlEndIdx = rawOutput.lastIndexOf(xmlEndTag)
        val xmlSlice = if (xmlEndIdx >= 0) {
            rawOutput.substring(xmlStart, xmlEndIdx + xmlEndTag.length)
        } else {
            rawOutput.substring(xmlStart)
        }

        val factory = DocumentBuilderFactory.newInstance().apply {
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            isExpandEntityReferences = false
        }
        val doc = factory.newDocumentBuilder()
            .parse(ByteArrayInputStream(xmlSlice.toByteArray(Charsets.UTF_8)))

        var count = 0
        val packageCounts = linkedMapOf<String, Int>()

        fun walkElement(el: Element, depth: Int): JsonObject {
            require(depth <= MAX_DEPTH) { "UI tree depth limit exceeded" }
            count++
            val pkg = el.getAttribute("package")
            if (pkg.isNotBlank() && pkg != "com.android.systemui") {
                packageCounts[pkg] = (packageCounts[pkg] ?: 0) + 1
            }

            val obj = JsonObject().apply {
                el.getAttribute("class").takeIf { it.isNotEmpty() }?.let { addProperty("cls", it) }
                pkg.takeIf { it.isNotEmpty() }?.let { addProperty("pkg", it) }
                el.getAttribute("text").takeIf { it.isNotEmpty() }?.let { addProperty("text", it) }
                el.getAttribute("content-desc").takeIf { it.isNotEmpty() }?.let { addProperty("desc", it) }
                el.getAttribute("resource-id").takeIf { it.isNotEmpty() }?.let { addProperty("res_id", it) }
                el.getAttribute("bounds").takeIf { it.isNotEmpty() }?.let { addProperty("bounds", it) }
                if (el.getAttribute("clickable") == "true") addProperty("clickable", true)
            }

            run {
                val children = JsonArray()
                val childNodes = el.childNodes
                for (i in 0 until childNodes.length) {
                    val child = childNodes.item(i)
                    if (child.nodeType == Node.ELEMENT_NODE) {
                        children.add(walkElement(child as Element, depth + 1))
                    }
                }
                if (children.size() > 0) {
                    obj.add("children", children)
                }
            }
            return obj
        }

        val rootEl = doc.documentElement
        val tree = walkElement(rootEl, 0)
        val dominantPkg = packageCounts.maxByOrNull { it.value }?.key ?: "unknown"

        val wrapper = JsonObject().apply {
            addProperty("format", "uiautomator_xml_tree_v1")
            addProperty("package_name", dominantPkg)
            add("root", tree)
            addProperty("node_count", count)
        }
        return SerializedUiTree(
            appPackage = dominantPkg,
            json = wrapper.toString(),
            nodeCount = count,
        )
    }

    private const val MAX_DEPTH = 48
}
