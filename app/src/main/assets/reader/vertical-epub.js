(function () {
    'use strict';
    var c = JSON.parse(document.getElementById('morealm-reader-config').textContent);
    var body = document.body;
    var silent = true;
    var activePage = 0;
    var nodes = [], starts = [], text = '', columns = [], pageOffsets = [0], contentExtent = 0;

    // 同一个 XHTML 的多个目录锚点只呈现对应区间，保留区间中的祖先容器。
    var start = c.fragment && document.getElementById(c.fragment);
    var end = c.endFragment && document.getElementById(c.endFragment);
    if (start || end) {
        var section = document.createRange();
        section.selectNodeContents(body);
        if (start) section.setStartBefore(start);
        if (end && (!start || (start.compareDocumentPosition(end) & 4))) section.setEndBefore(end);
        var fragment = section.cloneContents();
        body.textContent = '';
        body.appendChild(fragment);
    }
    var css = document.createElement('style');
    css.textContent = 'html{overflow:hidden!important;background:' + c.background + ';}' +
        'body{position:absolute!important;box-sizing:border-box!important;display:block!important;' +
        'margin:0!important;padding:0!important;left:' + c.left + 'px!important;right:' + c.right + 'px!important;' +
        'top:' + c.top + 'px!important;bottom:' + c.bottom + 'px!important;width:auto!important;height:auto!important;' +
        'overflow-x:auto!important;overflow-y:hidden!important;writing-mode:' + c.direction + '!important;' +
        'font-size:' + c.fontSize + 'px!important;line-height:' + c.lineHeight + ';letter-spacing:' + c.letterSpacing + 'em;' +
        'text-indent:' + c.indent + 'em;color:' + c.foreground + '!important;}' +
        'body::-webkit-scrollbar{display:none}img,svg{max-inline-size:100%;max-block-size:100%;object-fit:contain;}' +
        'p{margin-block-start:0;margin-block-end:' + c.paragraphSpacing + 'em;}' +
        (c.overrideTypography ? 'p,div,li,blockquote{text-indent:' + c.indent + 'em!important;line-height:' + c.lineHeight +
            '!important;margin-block-start:0!important;margin-block-end:' + c.paragraphSpacing + 'em!important;}' : '') +
        (c.hideImages ? 'img,svg{display:none!important}*{background-image:none!important}' : '') +
        (c.customFont ? '@font-face{font-family:MorealmUser;src:url("/__reader/font")}body,body *{font-family:MorealmUser!important;}' : '') +
        (c.backgroundImage ? 'html{background-image:url("/__reader/background");background-size:cover;background-position:center;}' : '');
    document.head.appendChild(css);
    if (c.language) body.lang = c.language;
    Array.prototype.forEach.call(document.images, function (image) {
        if ((c.blockedImages || []).some(function (src) {
            return src === image.src || src === image.getAttribute('src') || src === image.getAttribute('data-morealm-cache');
        })) image.style.setProperty('display', 'none', 'important');
    });

    function dimensions() {
        var width = Math.max(1, body.clientWidth);
        return { width: width, maximum: Math.max(0, body.scrollWidth - width), count: pageOffsets.length };
    }
    function indexText() {
        nodes = []; starts = []; text = ''; columns = []; body.scrollLeft = 0;
        var walker = document.createTreeWalker(body, NodeFilter.SHOW_TEXT);
        var node;
        while ((node = walker.nextNode())) {
            if (!node.nodeValue.trim() || node.parentElement.closest('style,script,rt,rtc,rp')) continue;
            var range = document.createRange(); range.selectNodeContents(node);
            if (!range.getClientRects().length) continue;
            starts.push(text.length); nodes.push(node); text += node.nodeValue;
            var viewport = body.getBoundingClientRect();
            Array.prototype.forEach.call(range.getClientRects(), function (rect) {
                if (rect.width < 0.5 || rect.height < 0.5) return;
                columns.push({start: c.direction === 'vertical-lr' ? rect.left - viewport.left : viewport.right - rect.right,
                    end: c.direction === 'vertical-lr' ? rect.right - viewport.left : viewport.right - rect.left,
                    top: rect.top, bottom: rect.bottom});
            });
        }
    }
    function rangeAt(cp) {
        cp = Math.max(0, Math.min(cp, Math.max(0, text.length - 1)));
        for (var i = nodes.length - 1; i >= 0; i--) {
            if (starts[i] <= cp) {
                var r = document.createRange();
                r.setStart(nodes[i], Math.min(cp - starts[i], nodes[i].length));
                r.setEnd(nodes[i], Math.min(cp - starts[i] + 1, nodes[i].length));
                return r;
            }
        }
        return null;
    }
    function buildPages() {
        var oldTail = document.getElementById('__morealm-tail');
        if (oldTail) oldTail.remove();
        var viewport = body.getBoundingClientRect(), width = Math.max(1, body.clientWidth);
        var occupied = columns.slice();
        Array.prototype.forEach.call(body.querySelectorAll('img,svg,table'), function (element) {
            var rect = element.getBoundingClientRect();
            occupied.push({start: c.direction === 'vertical-lr' ? rect.left - viewport.left : viewport.right - rect.right,
                end: c.direction === 'vertical-lr' ? rect.right - viewport.left : viewport.right - rect.left});
        });
        occupied.sort(function (a, b) { return a.start - b.start; });
        contentExtent = Math.max(width, body.scrollWidth);
        pageOffsets = [0];
        var start = 0;
        while (start + width < contentExtent - 1) {
            var limit = start + width, next = limit;
            // 页边界只落在字列之间；不把半个字留在屏幕边缘，也不跳过被遮住的列。
            for (var i = 0; i < occupied.length; i++) {
                var box = occupied[i];
                if (box.start > limit) break;
                if (box.start > start + 1 && box.start < limit - 1 && box.end > limit + 1 && box.end - box.start <= width) {
                    next = Math.min(next, box.start);
                }
            }
            if (next <= start + 1) next = limit;
            pageOffsets.push(next); start = next;
        }
        if (!c.continuous) {
            var tail = document.createElement('div'); tail.id = '__morealm-tail';
            tail.style.cssText = 'width:' + width + 'px;height:1px;margin:0;padding:0;border:0;visibility:hidden';
            body.appendChild(tail);
        }
    }
    function pageAt(offset) {
        var page = 0;
        for (var i = 1; i < pageOffsets.length && pageOffsets[i] <= offset + 1; i++) page = i;
        return page;
    }
    function cpAtViewport() {
        var viewport = body.getBoundingClientRect(), offset = Math.abs(body.scrollLeft);
        var visible = columns.filter(function (rect) { return rect.end > offset + 1 && rect.start < offset + body.clientWidth - 1; });
        visible.sort(function (a, b) { return a.start - b.start || a.top - b.top; });
        for (var i = 0; i < visible.length; i++) {
            var rect = visible[i];
            var x = c.direction === 'vertical-lr' ? viewport.left + (rect.start + rect.end) / 2 - offset
                : viewport.right - (rect.start + rect.end) / 2 + offset;
            if (x < viewport.left || x > viewport.right) continue;
            var range = document.caretRangeFromPoint(x, Math.max(viewport.top + 1, rect.top + 2));
            if (!range) continue;
            var at = nodes.indexOf(range.startContainer);
            if (at >= 0) return starts[at] + range.startOffset;
        }
        return 0;
    }
    function sendPosition() {
        if (silent) return;
        var d = dimensions(), offset = Math.abs(body.scrollLeft);
        var page = c.continuous && offset >= d.maximum - 1 ? d.count - 1 : pageAt(offset);
        activePage = page;
        var cp = cpAtViewport();
        MorealmReader.onPosition(c.version, cp, page, d.count, text.slice(cp, cp + 40));
    }
    function showPage(page, quiet, smooth) {
        var d = dimensions();
        activePage = Math.max(0, Math.min(page, d.count - 1));
        silent = !!quiet;
        var offset = Math.min(pageOffsets[activePage], d.maximum);
        var boundary = pageOffsets[activePage + 1] || contentExtent;
        var blank = c.continuous ? 0 : Math.max(0, d.width - (boundary - pageOffsets[activePage]));
        body.style.clipPath = c.direction === 'vertical-lr' ? 'inset(0 ' + blank + 'px 0 0)' : 'inset(0 0 0 ' + blank + 'px)';
        body.scrollTo({left: c.direction === 'vertical-lr' ? offset : -offset, behavior: smooth ? 'smooth' : 'auto'});
        if (!quiet) requestAnimationFrame(sendPosition);
    }
    function restore() {
        var cp = Math.max(0, c.position || 0);
        if (c.snippet) {
            var exact = text.indexOf(c.snippet);
            if (exact >= 0) cp = exact;
            else {
                var needle = c.snippet.replace(/\s/g, '');
                var compact = '', mapping = [];
                for (var i = 0; i < text.length; i++) if (!/\s/.test(text[i])) { compact += text[i]; mapping.push(i); }
                var found = compact.indexOf(needle);
                if (needle && found >= 0) cp = mapping[found];
            }
        }
        var d = dimensions();
        if (c.lastPage) { showPage(d.count - 1, true, false); return; }
        var target = rangeAt(cp);
        if (target && (cp > 0 || c.snippet)) {
            var bounds = target.getBoundingClientRect(), viewport = body.getBoundingClientRect();
            var offset = c.direction === 'vertical-lr' ? bounds.left - viewport.left : viewport.right - bounds.right;
            showPage(pageAt(Math.max(0, offset)), true, false);
        } else showPage(Math.round((c.progress || 0) / 100 * (d.count - 1)), true, false);
    }
    window.MorealmPage = {show: showPage, notify: function () { silent = false; sendPosition(); },
        relayout: function (cp, snippet) {
            silent = true; c.position = cp; c.snippet = snippet; c.lastPage = false;
            var tail = document.getElementById('__morealm-tail'); if (tail) tail.remove();
            indexText(); buildPages(); restore();
            requestAnimationFrame(function () { silent = false; sendPosition(); MorealmReader.onReady(c.version); });
        }};
    var pending = Array.prototype.map.call(document.images, function (image) {
        return new Promise(function (resolve) { if (image.complete) resolve(); else { image.onload = resolve; image.onerror = resolve; } });
    });
    pending.push(document.fonts ? document.fonts.ready : Promise.resolve());
    Promise.all(pending).then(function () {
        indexText(); buildPages(); restore();
        requestAnimationFrame(function () {
            silent = false; sendPosition();
            MorealmReader.onReady(c.version);
            var scheduled = false;
            body.addEventListener('scroll', function () {
                if (scheduled || silent) return;
                scheduled = true;
                requestAnimationFrame(function () { scheduled = false; sendPosition(); });
            }, {passive: true});
        });
    });
}());
