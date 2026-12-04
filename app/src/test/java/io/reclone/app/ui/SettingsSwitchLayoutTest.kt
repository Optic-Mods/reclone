package io.reclone.app.ui

import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Regression test for the ReClone runtime crash on Android 14:
 *
 * ```
 * java.lang.NullPointerException: Attempt to invoke interface method
 * 'int java.lang.CharSequence.length()' on a null object reference
 *     at android.text.StaticLayout.<init>(StaticLayout.java:527)
 *     at androidx.appcompat.widget.SwitchCompat.makeLayout(SwitchCompat.java:993)
 *     at androidx.appcompat.widget.SwitchCompat.onMeasure(SwitchCompat.java:914)
 * ```
 *
 * `SwitchCompat` (and therefore `MaterialSwitch`) builds a `StaticLayout` from its on/off text
 * during measurement when `showText` is true. If a switch is inflated without a style that sets
 * `showText=false` (or without both `textOn` and `textOff`), the text is null and the screen
 * crashes while being laid out.
 *
 * This test walks every layout in the app and every switch it declares, resolving the style
 * chain, so a future layout edit cannot silently reintroduce the crash.
 */
class SettingsSwitchLayoutTest {

    @Test
    fun everySwitchResolvesSafeOnOffText() {
        val resDir = resDirectory()
        val styles = readStyles(File(resDir, "values/styles.xml"))
        val problems = mutableListOf<String>()

        val layouts = File(resDir, "layout").listFiles { file -> file.extension == "xml" }.orEmpty()
        assertTrue("no layouts found under ${resDir.path}", layouts.isNotEmpty())

        layouts.sortedBy { it.name }.forEach { layout ->
            val document = parse(layout)
            val nodes = document.getElementsByTagName("*")
            for (index in 0 until nodes.length) {
                val element = nodes.item(index) as? Element ?: continue
                if (!isSwitchWidget(element.tagName)) continue
                val id = element.getAttribute("android:id").removePrefix("@+id/").ifEmpty { "<no id>" }
                if (isSafe(element, styles)) continue
                problems += "${layout.name}: switch '$id' has no showText=false and no textOn/textOff"
            }
        }

        assertTrue(problems.joinToString(separator = "\n"), problems.isEmpty())
    }

    @Test
    fun projectSwitchStyleIsSafe() {
        val styles = readStyles(File(resDirectory(), "values/styles.xml"))
        val style = styles[PROJECT_SWITCH_STYLE]
        assertTrue("missing style $PROJECT_SWITCH_STYLE", style != null)
        val resolved = resolveStyleAttributes(PROJECT_SWITCH_STYLE, styles)
        assertTrue(
            "style $PROJECT_SWITCH_STYLE must set showText=false",
            resolved["showText"] == "false"
        )
        assertTrue(
            "style $PROJECT_SWITCH_STYLE must set a non-null android:textOn",
            !resolved["android:textOn"].isNullOrBlank()
        )
        assertTrue(
            "style $PROJECT_SWITCH_STYLE must set a non-null android:textOff",
            !resolved["android:textOff"].isNullOrBlank()
        )
    }

    @Test
    fun themeRegistersTheSafeSwitchStyle() {
        val resDir = resDirectory()
        val themes = File(resDir, "values/themes.xml").readText()
        assertTrue(
            "Theme.ReClone must declare materialSwitchStyle = $PROJECT_SWITCH_STYLE, otherwise " +
                "MaterialSwitch resolves no style and measures null text",
            themes.contains("<item name=\"materialSwitchStyle\">@style/$PROJECT_SWITCH_STYLE</item>")
        )
    }

    private fun isSafe(element: Element, styles: Map<String, Style>): Boolean {
        if (element.getAttribute("app:showText") == "false") return true
        if (element.getAttribute("showText") == "false") return true
        if (element.getAttribute("android:textOn").isNotBlank() &&
            element.getAttribute("android:textOff").isNotBlank()
        ) {
            return true
        }
        val styleName = element.getAttribute("style").removePrefix("@style/")
        if (styleName.isEmpty()) return false
        if (styleName in LIBRARY_SAFE_STYLES) return true
        if (!styles.containsKey(styleName)) return false
        val resolved = resolveStyleAttributes(styleName, styles)
        return resolved["showText"] == "false" ||
            (!resolved["android:textOn"].isNullOrBlank() && !resolved["android:textOff"].isNullOrBlank())
    }

    private fun resolveStyleAttributes(name: String, styles: Map<String, Style>): Map<String, String> {
        val chain = mutableListOf<Style>()
        var current: Style? = styles[name]
        val seen = mutableSetOf<String>()
        while (current != null && seen.add(current.name)) {
            chain += current
            current = current.parent?.let { styles[it] }
        }
        val resolved = mutableMapOf<String, String>()
        // Parent first so a child style can override it.
        chain.asReversed().forEach { resolved.putAll(it.items) }
        return resolved
    }

    private fun readStyles(file: File): Map<String, Style> {
        if (!file.exists()) return emptyMap()
        val document = parse(file)
        val nodes = document.getElementsByTagName("style")
        val result = mutableMapOf<String, Style>()
        for (index in 0 until nodes.length) {
            val element = nodes.item(index) as? Element ?: continue
            val name = element.getAttribute("name")
            if (name.isEmpty()) continue
            val items = mutableMapOf<String, String>()
            val children = element.childNodes
            for (childIndex in 0 until children.length) {
                val child = children.item(childIndex)
                if (child.nodeType != Node.ELEMENT_NODE) continue
                val item = child as Element
                items[item.getAttribute("name")] = item.textContent.trim()
            }
            result[name] = Style(name, element.getAttribute("parent").removePrefix("@style/"), items)
        }
        return result
    }

    private fun parse(file: File): org.w3c.dom.Document {
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = false
        return factory.newDocumentBuilder().parse(file)
    }

    private fun isSwitchWidget(tagName: String): Boolean = tagName in SWITCH_WIDGETS

    /** Unit tests run with the module directory as working directory. */
    private fun resDirectory(): File {
        val candidates = listOf(
            File("src/main/res"),
            File("app/src/main/res"),
            File("../app/src/main/res")
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("could not locate app/src/main/res from ${File(".").absolutePath}")
    }

    private data class Style(
        val name: String,
        val parent: String?,
        val items: Map<String, String>
    )

    private companion object {
        const val PROJECT_SWITCH_STYLE = "Widget.ReClone.CompoundButton.MaterialSwitch"

        val SWITCH_WIDGETS = setOf(
            "Switch",
            "android.widget.Switch",
            "SwitchCompat",
            "androidx.appcompat.widget.SwitchCompat",
            "SwitchMaterial",
            "com.google.android.material.switchmaterial.SwitchMaterial",
            "MaterialSwitch",
            "com.google.android.material.materialswitch.MaterialSwitch"
        )

        /**
         * Library styles whose own parent chain sets `showText=false`. They are safe, but the
         * project style is still preferred because it does not depend on a Material3 theme.
         */
        val LIBRARY_SAFE_STYLES = setOf(
            "Widget.AppCompat.CompoundButton.Switch",
            "Widget.Material3.CompoundButton.MaterialSwitch",
            "Widget.MaterialComponents.CompoundButton.Switch"
        )
    }
}
