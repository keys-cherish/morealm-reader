package com.morealm.app.domain.entity.rule

import kotlinx.serialization.Serializable

/**
 * A discovery item from a Legado compatible source.
 *
 * Older source files only contain [title] and [url]. Newer files use the same
 * item list for filters and actions, so retaining the optional fields here is
 * important: unknown fields would otherwise be silently discarded during
 * import and the source would degrade to a row of inert URL chips.
 *
 * [url] is a navigation URL for [Type.URL]. For action controls, [action] is
 * evaluated only after an explicit user event and receives the source scoped
 * `infoMap` binding. A null URL with no action is a section label.
 */
@Serializable
data class ExploreKind(
    val title: String = "",
    val url: String? = null,
    val type: String = Type.URL,
    val action: String? = null,
    /** Select/toggle options. Null entries are accepted for old source files. */
    val chars: List<String?>? = null,
    val default: String? = null,
    val viewName: String? = null,
    val style: FlexChildStyle? = null,
) {

    object Type {
        const val URL = "url"
        const val TEXT = "text"
        const val BUTTON = "button"
        const val TOGGLE = "toggle"
        const val SELECT = "select"

        // Lowercase aliases match the Legado source API and make imported
        // compatibility helpers easier to port without string literals.
        const val url = URL
        const val text = TEXT
        const val button = BUTTON
        const val toggle = TOGGLE
        const val select = SELECT
    }

    fun style(): FlexChildStyle {
        return style ?: FlexChildStyle.defaultStyle
    }

    /** Unknown types must not become executable controls by accident. */
    fun normalizedType(): String = when (type.lowercase()) {
        Type.URL, Type.TEXT, Type.BUTTON, Type.TOGGLE, Type.SELECT -> type.lowercase()
        else -> Type.URL
    }

    /** Human-readable label. Quoted viewName values are a common source format. */
    fun displayName(): String {
        val view = viewName?.trim()
        if (!view.isNullOrBlank() && view.length >= 2 &&
            ((view.first() == '\'' && view.last() == '\'') ||
                (view.first() == '"' && view.last() == '"'))
        ) {
            return view.substring(1, view.length - 1)
        }
        // Unquoted viewName is a JS expression in the reference format. It is
        // intentionally not evaluated while composing the screen because that
        // could perform source side effects during rendering; title is the safe
        // fallback until an explicit action refreshes the controls.
        return title
    }

    /**
     * Some older sources encode a one-shot button as a URL item whose URL is
     * actually a Java/source script. Keep ordinary paged URLs navigable while
     * exposing that legacy form as an explicit action. Explicit [action] is
     * honored for button/input controls; URL items retain navigation semantics.
     */
    fun actionScript(): String? {
        if (title.startsWith("ERROR:")) return null
        if (normalizedType() != Type.URL) {
            action?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
            return null
        }
        val candidate = url?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (candidate.contains("{{") || candidate.contains("page", ignoreCase = true)) return null
        return candidate.takeIf {
            it.startsWith("@js:", ignoreCase = true) ||
                it.startsWith("<js>", ignoreCase = true) ||
                it.startsWith("javascript:", ignoreCase = true) ||
                it.startsWith("java.", ignoreCase = true) ||
                it.startsWith("source.", ignoreCase = true) ||
                it.contains("java.refreshExplore(", ignoreCase = true) ||
                it.contains("java.startBrowser(", ignoreCase = true) ||
                it.contains("java.showBrowser(", ignoreCase = true) ||
                it.contains("java.open(", ignoreCase = true) ||
                it.contains("java.toast(", ignoreCase = true) ||
                it.contains("java.longToast(", ignoreCase = true) ||
                it.contains("source.setVariable(", ignoreCase = true) ||
                it.contains("source.put(", ignoreCase = true) ||
                it.contains("source.get(", ignoreCase = true)
        }
    }
}
