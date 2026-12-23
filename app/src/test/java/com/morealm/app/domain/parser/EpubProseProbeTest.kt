package com.morealm.app.domain.parser

import com.morealm.epub.EpubBook
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class EpubProseProbeTest {
    private val prose = "<p>" + "夜晚的天文台仍亮着一盏灯。".repeat(12) + "</p>"

    private fun classify(body: String, fixed: Boolean = false, auxiliary: Boolean = false): Boolean {
        val file = File.createTempFile("illustrated", ".epub")
        try {
            ZipOutputStream(file.outputStream()).use { out ->
                fun put(path: String, value: String) {
                    out.putNextEntry(ZipEntry(path))
                    out.write(value.toByteArray())
                    out.closeEntry()
                }
                put("mimetype", "application/epub+zip")
                put("META-INF/container.xml", """<container><rootfiles><rootfile full-path="content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""")
                val manifest = StringBuilder()
                val spine = StringBuilder()
                for (i in 1..8) {
                    manifest.append("""<item id="i$i" href="$i.jpg" media-type="image/jpeg"/><item id="p$i" href="$i.xhtml" media-type="application/xhtml+xml"/>""")
                    val linear = if (auxiliary && i == 6) "no" else "yes"
                    spine.append("""<itemref idref="p$i" linear="$linear"/>""")
                    put("$i.jpg", "placeholder")
                    put("$i.xhtml", """<html><body><img src="$i.jpg"/>${if (i == 6) body else ""}</body></html>""")
                }
                val layout = if (fixed) "pre-paginated" else "reflowable"
                put("content.opf", """<package version="3.0"><metadata><meta property="rendition:layout">$layout</meta></metadata><manifest>$manifest<item id="toc" href="nav.xhtml" properties="nav" media-type="application/xhtml+xml"/></manifest><spine>$spine</spine></package>""")
                put("nav.xhtml", "<html><body><nav>${prose.repeat(4)}</nav></body></html>")
            }
            return EpubBook.open(file.absolutePath).use { EpubParser.isComicViaCore(it) }
        } finally {
            file.delete()
        }
    }

    @Test fun `only a printed index can supply missing chapter targets and retains fragments`() {
        val link = """<a href="p-002.xhtml#start"><ruby>星<rt>ほし</rt></ruby>空</a>"""
        assertTrue(EpubPrintedContents.targets("item/p-toc.xhtml", "<body>$link</body>").isEmpty())
        val targets = EpubPrintedContents.targets("item/p-toc.xhtml", """<body class="p-toc">
            $link<a href="p-002.xhtml#end">第二节</a><a href="#local">本页</a>
            <a href="https://example.org/outside">站外</a><a class="noteref" href="notes.xhtml#n">注</a></body>""")
        assertTrue(targets.size == 1)
        assertTrue(targets["item/p-002.xhtml"] == EpubPrintedContents.Target("item/p-002.xhtml#start", "星空"))
    }

    @Test fun `a short illustrated novel does not disappear into the comic viewer`() {
        assertTrue(EpubParser.classifyByStructure(9, 8, 23300))
        assertFalse(classify(prose.repeat(4)))
    }

    @Test fun `fixed layout and non-linear appendix do not override a comic`() {
        assertTrue(classify(prose.repeat(4), fixed = true))
        assertTrue(classify(prose.repeat(4), auxiliary = true))
    }

    @Test fun `image wrappers with descriptions, CSS and annotations are not novel chapters`() {
        assertTrue(classify("<style>${prose.repeat(3)}</style><p>图注</p><aside>${prose.repeat(4)}</aside>"))
        assertFalse(EpubProseProbe.containsProse("<p><ruby>星<rt>${"音".repeat(400)}</rt></ruby></p>".repeat(4)))
    }
}
