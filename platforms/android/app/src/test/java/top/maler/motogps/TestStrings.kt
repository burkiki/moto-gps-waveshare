package top.maler.motogps

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import top.maler.motogps.core.AppStrings

/** Resolves R.string ids against the default (English) strings.xml in JVM tests. */
object TestStrings {
    fun install() {
        if (AppStrings.resolver != null) return
        val file = listOf("src/main/res/values/strings.xml", "app/src/main/res/values/strings.xml")
            .map(::File).first { it.isFile }
        val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
            .getElementsByTagName("string")
        val byName = (0 until nodes.length).associate {
            val e = nodes.item(it) as Element
            e.getAttribute("name") to e.textContent.replace("\\'", "'").replace("\\\"", "\"")
        }
        val byId = R.string::class.java.fields.associate { it.getInt(null) to byName.getValue(it.name) }
        AppStrings.resolver = { id, args -> byId.getValue(id).let { if (args.isEmpty()) it else String.format(it, *args) } }
    }
}
