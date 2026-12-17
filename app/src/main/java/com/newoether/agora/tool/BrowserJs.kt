package com.newoether.agora.tool

import org.json.JSONObject

/**
 * JavaScript payloads for [BrowserController], split out to keep that file
 * under the project's 800-line limit. Each returns a JSON string
 * (or a plain status string).
 */
internal object BrowserJs {
    // --- JavaScript payloads. Each returns a JSON string (or plain status string). ---

    internal val SNAPSHOT_JS = """
        (function() {
          var els = [];
          var nodes = document.querySelectorAll(
            'a[href], button, input, textarea, select, [role="button"], [role="link"], [onclick], summary'
          );
          document.querySelectorAll('[data-agora-idx]').forEach(function(n) {
            n.removeAttribute('data-agora-idx');
          });
          var idx = 0;
          for (var ni = 0; ni < nodes.length && idx < 120; ni++) {
            var el = nodes[ni];
            var r = el.getBoundingClientRect();
            var style = window.getComputedStyle(el);
            if (style.display === 'none' || style.visibility === 'hidden') continue;
            if (r.width === 0 && r.height === 0) continue;
            el.setAttribute('data-agora-idx', String(idx));
            var kind = el.tagName.toLowerCase();
            if (kind === 'input') kind = 'input:' + (el.type || 'text');
            var isSecret = el.type === 'password' ||
              el.getAttribute('data-agora-secret') === '1';
            var label = (el.innerText || (isSecret ? '' : el.value) || el.getAttribute('aria-label') ||
                         el.placeholder || el.title || '').trim().replace(/\s+/g, ' ').slice(0, 80);
            var extra = '';
            if (isSecret) extra = el.value ? 'value: •••••••• (hidden)' : 'password field';
            else if (el.tagName === 'A' && el.href) extra = el.href.slice(0, 120);
            else if (el.placeholder) extra = 'placeholder: ' + el.placeholder.slice(0, 60);
            else if (el.value && kind.indexOf('input') === 0) extra = 'value: ' + String(el.value).slice(0, 60);
            els.push({i: idx, kind: kind, label: label, extra: extra});
            idx++;
          }
          var text = '';
          if (document.body) {
            text = (document.body.innerText || '').replace(/\n{3,}/g, '\n\n').trim().slice(0, 20000);
          }
          return JSON.stringify({
            url: location.href, title: document.title, elements: els, text: text
          });
        })()
    """.trimIndent()

    internal val READ_JS = """
        (function() {
          if (!document.body) return '';
          var clone = document.body.cloneNode(true);
          clone.querySelectorAll('script, style, noscript, svg, nav, footer, header').forEach(function(n) { n.remove(); });
          var main = clone.querySelector('article, main, [role="main"]') || clone;
          return (main.innerText || '').replace(/\n{3,}/g, '\n\n').trim().slice(0, 40000);
        })()
    """.trimIndent()


    /**
     * In-page agent cursor: a dot + expanding ring at the point the agent acts, so the
     * user watching the live view sees exactly where it clicked/typed. Pure DOM overlay,
     * removed after ~1.4s. [x]/[y] are viewport CSS pixels.
     */
    internal val CURSOR_JS = """
        function agoraCursor(x, y) {
          var old = document.getElementById('agora-agent-cursor');
          if (old) old.remove();
          var d = document.createElement('div');
          d.id = 'agora-agent-cursor';
          d.style.cssText = 'position:fixed;left:' + x + 'px;top:' + y + 'px;' +
            'width:14px;height:14px;margin:-7px 0 0 -7px;border-radius:50%;' +
            'background:rgba(37,99,235,.9);border:2px solid #fff;z-index:2147483647;' +
            'pointer-events:none;box-shadow:0 0 0 0 rgba(37,99,235,.55);' +
            'transition:box-shadow .9s ease-out,opacity .4s ease-in .9s;';
          document.documentElement.appendChild(d);
          requestAnimationFrame(function() {
            d.style.boxShadow = '0 0 0 26px rgba(37,99,235,0)';
            d.style.opacity = '0';
          });
          setTimeout(function() { d.remove(); }, 1400);
        }
    """.trimIndent()

    internal fun clickJs(targetExpr: String): String = """
        (function() {
          $CURSOR_JS
          var el = $targetExpr;
          if (!el) return 'not-found';
          el.scrollIntoView({block: 'center'});
          var r = el.getBoundingClientRect();
          agoraCursor(r.left + r.width / 2, r.top + r.height / 2);
          var label = (el.innerText ||
            (el.type === 'password' || el.getAttribute('data-agora-secret') === '1' ? '' : el.value) ||
            el.getAttribute('aria-label') || el.tagName)
            .trim().replace(/\s+/g, ' ').slice(0, 80);
          el.focus && el.focus();
          ['pointerdown', 'mousedown', 'pointerup', 'mouseup', 'click'].forEach(function(type) {
            el.dispatchEvent(new MouseEvent(type, {bubbles: true, cancelable: true, view: window}));
          });
          if (el.tagName === 'A' && el.href && !el.getAttribute('onclick')) {
            // Some SPA links only react to a real click(); the dispatched events above
            // usually suffice, and a hard navigation here would break SPA routing.
          }
          return 'ok: ' + el.tagName.toLowerCase() + ' "' + label + '"';
        })()
    """.trimIndent()

    internal fun clickByIndexJs(index: Int): String =
        clickJs("document.querySelector('[data-agora-idx=\"$index\"]')")

    internal fun clickBySelectorJs(selector: String): String =
        clickJs("document.querySelector(${JSONObject.quote(selector)})")

    internal fun clickByTextJs(text: String): String = clickJs(
        """
        (function() {
          var want = ${JSONObject.quote(text)}.toLowerCase();
          var nodes = document.querySelectorAll('a, button, [role="button"], [role="link"], input[type="submit"], input[type="button"], summary, label');
          var partial = null;
          for (var i = 0; i < nodes.length; i++) {
            var t = (nodes[i].innerText || nodes[i].value || '').trim().toLowerCase();
            if (t === want) return nodes[i];
            if (!partial && t.indexOf(want) !== -1) partial = nodes[i];
          }
          return partial;
        })()
        """.trimIndent()
    )

    internal fun typeJs(targetExpr: String, text: String, submit: Boolean): String = """
        (function() {
          $CURSOR_JS
          var el = $targetExpr;
          if (!el) return 'not-found';
          el.scrollIntoView({block: 'center'});
          var r = el.getBoundingClientRect();
          agoraCursor(r.left + Math.min(24, r.width / 2), r.top + r.height / 2);
          el.focus();
          var value = ${JSONObject.quote(text)};
          if (el.isContentEditable) {
            el.textContent = value;
          } else if (el instanceof HTMLTextAreaElement || el instanceof HTMLInputElement) {
            var proto = el instanceof HTMLTextAreaElement
              ? window.HTMLTextAreaElement.prototype
              : window.HTMLInputElement.prototype;
            var setter = Object.getOwnPropertyDescriptor(proto, 'value');
            if (setter && setter.set) setter.set.call(el, value); else el.value = value;
          } else {
            el.value = value;
          }
          el.dispatchEvent(new Event('input', {bubbles: true}));
          el.dispatchEvent(new Event('change', {bubbles: true}));
          var label = (el.getAttribute('aria-label') || el.placeholder || el.name || el.tagName)
            .slice(0, 80);
          if ($submit) {
            ['keydown', 'keypress', 'keyup'].forEach(function(type) {
              el.dispatchEvent(new KeyboardEvent(type, {
                bubbles: true, cancelable: true, key: 'Enter', code: 'Enter', keyCode: 13
              }));
            });
            if (el.form) {
              if (el.form.requestSubmit) el.form.requestSubmit(); else el.form.submit();
            }
          }
          return 'ok: ' + el.tagName.toLowerCase() + ' "' + label + '"';
        })()
    """.trimIndent()

    internal fun typeByIndexJs(index: Int, text: String, submit: Boolean): String =
        typeJs("document.querySelector('[data-agora-idx=\"$index\"]')", text, submit)

    internal fun typeBySelectorJs(selector: String, text: String, submit: Boolean): String =
        typeJs("document.querySelector(${JSONObject.quote(selector)})", text, submit)
}
