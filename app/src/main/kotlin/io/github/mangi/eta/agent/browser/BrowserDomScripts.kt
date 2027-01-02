package io.github.mangi.eta.agent.browser

import org.json.JSONObject

/**
 * Agent 浏览器注入页面的读取与交互脚本。
 *
 * DOM 遍历保留节点、时间、字段和输出上限，避免网页规模导致 Binder 或模型上下文溢出。
 */
internal object BrowserDomScripts {
    /**
     * 把"在新标签页打开"改写成本页打开。
     *
     * 每页注入一次，用 `__etaBlankPatch` / `__etaOpenPatch` 去重；SPA 换路由不会重复挂钩。
     * `window.open` 只在参数是 http(s) 时接管——其余（`about:blank`、blob、空串）保持返回 null，
     * 让页面按"弹窗被拦"的既有分支走，比伪造一个窗口对象安全。
     */
    fun keepBlankLinksInPlace(): String =
        """
        (function () {
          if (!window.__etaBlankPatch) {
            window.__etaBlankPatch = true;
            document.addEventListener('click', function (event) {
              var node = event.target;
              while (node && node !== document && !(node instanceof HTMLAnchorElement)) {
                node = node.parentNode;
              }
              if (node && node.target === '_blank') node.target = '_self';
            }, true);
            document.addEventListener('submit', function (event) {
              var form = event.target;
              if (form instanceof HTMLFormElement && form.target === '_blank') form.target = '_self';
            }, true);
          }
          if (!window.__etaOpenPatch) {
            window.__etaOpenPatch = true;
            window.open = function (url) {
              if (typeof url === 'string' && /^https?:/i.test(url)) {
                window.location.href = url;
                return window;
              }
              return null;
            };
          }
        })();
        """.trimIndent()

    fun wrap(body: String): String =
        """
        (function() {
          var MAX_FIELD_CHARS = 240;
          var MAX_URL_CHARS = 320;
          var MAX_DOCUMENT_CHARS = 200000;
          var MAX_SELECTOR_CHARS = 240;
          /** 句柄指纹的位置容差（像素）：页面平移几像素不算换人，真的重排才算。 */
          var REF_BOUND_TOLERANCE = 4;
          var MAX_OPTION_ITEMS = 12;
          var MAX_STAMP_NODES = 200000;

          function boundedString(value, limit) {
            var max = Math.max(0, Number(limit) || MAX_FIELD_CHARS);
            var text = String(value == null ? '' : value);
            if (text.length > max * 4) text = text.slice(0, max * 4);
            return text.slice(0, max);
          }
          function cleanInline(value, limit) {
            var max = Math.max(0, Number(limit) || MAX_FIELD_CHARS);
            return boundedString(value, max * 4)
              .replace(/[\t\r\n ]+/g, ' ')
              .trim()
              .slice(0, max);
          }
          function cleanBlock(value, limit) {
            var max = Math.max(0, Number(limit) || MAX_DOCUMENT_CHARS);
            return boundedString(value, max * 2)
              .replace(/\r/g, '')
              .replace(/[\t ]+\n/g, '\n')
              .replace(/\n[\t ]+/g, '\n')
              .replace(/[\t ]{2,}/g, ' ')
              .replace(/\n{3,}/g, '\n\n')
              .trim()
              .slice(0, max);
          }
          function visible(element) {
            if (!element || !(element instanceof Element)) return false;
            if (element.tagName && element.tagName.toLowerCase() === 'input' &&
                String(element.getAttribute('type') || '').toLowerCase() === 'hidden') return false;
            var ancestor = element;
            var depth = 0;
            while (ancestor && depth < 40) {
              if (ancestor.hidden || ancestor.hasAttribute('inert') ||
                  ancestor.getAttribute('aria-hidden') === 'true') return false;
              var style = window.getComputedStyle(ancestor);
              if (style.display === 'none' || style.visibility === 'hidden' ||
                  style.visibility === 'collapse' || style.contentVisibility === 'hidden' ||
                  Number(style.opacity || 1) <= 0) return false;
              if ((style.clip && style.clip !== 'auto') ||
                  (style.clipPath && style.clipPath !== 'none')) return false;
              ancestor = ancestor.parentElement;
              depth++;
            }
            if (ancestor) return false;
            var rect = element.getBoundingClientRect();
            var tag = String(element.tagName || '').toLowerCase();
            if (window.getComputedStyle(element).display === 'contents' || tag === 'html' || tag === 'body') {
              return true;
            }
            if (rect.right + window.scrollX <= 0 || rect.bottom + window.scrollY <= 0) return false;
            return rect.width > 0 && rect.height > 0 && element.getClientRects().length > 0;
          }
          function enabled(element) {
            return visible(element) && !element.disabled &&
              element.getAttribute('aria-disabled') !== 'true' &&
              !element.hasAttribute('inert');
          }
          function editable(element) {
            if (!enabled(element) || element.readOnly) return false;
            if (element.isContentEditable) return true;
            var tag = (element.tagName || '').toLowerCase();
            if (tag === 'textarea') return true;
            if (tag !== 'input') return false;
            var type = String(element.getAttribute('type') || 'text').toLowerCase();
            return !['hidden','file','button','submit','reset','image','checkbox','radio'].includes(type);
          }
          function cssEscape(value) {
            if (window.CSS && CSS.escape) return CSS.escape(boundedString(value, 180));
            return boundedString(value, 180).replace(/[^a-zA-Z0-9_-]/g, function(ch) {
              return '\\' + ch.charCodeAt(0).toString(16) + ' ';
            });
          }
          function selectorFor(element) {
            if (!element || !(element instanceof Element)) return null;
            if (element.id) {
              var byId = '#' + cssEscape(element.id);
              try { if (document.querySelectorAll(byId).length === 1) return byId; } catch (_) {}
            }
            var parts = [];
            var node = element;
            var depth = 0;
            while (node && node.nodeType === Node.ELEMENT_NODE && node !== document.body && depth < 20) {
              var part = String(node.tagName || '').toLowerCase();
              var parent = node.parentElement;
              if (!part) break;
              if (parent) {
                var position = 0;
                var count = 0;
                for (var index = 0; index < parent.children.length && index < 2000; index++) {
                  if (parent.children[index].tagName === node.tagName) {
                    count++;
                    if (parent.children[index] === node) position = count;
                  }
                }
                if (count > 1 && position > 0) part += ':nth-of-type(' + position + ')';
              }
              parts.unshift(part);
              var candidate = parts.join(' > ');
              if (candidate.length > MAX_SELECTOR_CHARS) break;
              try { if (document.querySelectorAll(candidate).length === 1) return candidate; } catch (_) {}
              node = parent;
              depth++;
            }
            return boundedString(parts.join(' > '), MAX_SELECTOR_CHARS) || null;
          }
          function absoluteUrl(value) {
            if (!value) return null;
            try {
              var parsed = new URL(boundedString(value, 2048), document.baseURI);
              return boundedString(parsed.href, MAX_URL_CHARS);
            } catch (_) { return null; }
          }
          function collectVisibleText(root, maxChars, nodeLimit, sharedDeadline) {
            var limit = Math.max(0, Math.min(Number(maxChars) || 0, MAX_DOCUMENT_CHARS));
            var maxNodes = Math.max(1, Math.min(Number(nodeLimit) || 1, 12000));
            var parts = [];
            var chars = 0;
            var nodes = 0;
            var truncated = false;
            var deadline = Number(sharedDeadline) || (Date.now() + 500);
            if (!root) return { text: '', truncated: false, nodes: 0 };
            var walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT);
            var item;
            while ((item = walker.nextNode())) {
              nodes++;
              if (nodes > maxNodes || (nodes % 64 === 0 && Date.now() > deadline)) {
                truncated = true;
                break;
              }
              var parent = item.parentElement;
              if (!parent || !visible(parent)) continue;
              var tag = String(parent.tagName || '').toLowerCase();
              if (['script','style','noscript','template','svg','canvas','iframe'].includes(tag)) continue;
              var remaining = limit - chars;
              if (remaining <= 0) {
                truncated = true;
                break;
              }
              var text = cleanInline(item.nodeValue, Math.min(remaining, 2000));
              if (!text) continue;
              parts.push(text);
              chars += text.length + 1;
            }
            return {
              text: cleanBlock(parts.join('\n'), limit),
              truncated: truncated,
              nodes: Math.min(nodes, maxNodes)
            };
          }
          function visibleText(root, maxChars, nodeLimit, sharedDeadline) {
            return collectVisibleText(root, maxChars, nodeLimit, sharedDeadline).text;
          }
          function describe(element, sharedDeadline, withMark) {
            var rect = element.getBoundingClientRect();
            var tag = String(element.tagName || '').toLowerCase();
            var result = {
              selector: selectorFor(element),
              tag: boundedString(tag, 32),
              role: cleanInline(element.getAttribute('role'), 48) || null,
              text: visibleText(element, 160, 400, sharedDeadline),
              aria_label: cleanInline(element.getAttribute('aria-label'), 100),
              placeholder: cleanInline(element.getAttribute('placeholder'), 100),
              href: absoluteUrl(element.getAttribute('href')),
              type: cleanInline(element.getAttribute('type'), 32) || null,
              value: stateValue(element),
              visible: visible(element),
              enabled: enabled(element),
              bounds: {
                x: Math.round(rect.left), y: Math.round(rect.top),
                width: Math.round(rect.width), height: Math.round(rect.height)
              }
            };
            if (tag === 'select') result.options = optionSummaries(element);
            if (withMark) result.match_at = documentBounds(element);
            return result;
          }
          function submitFrom(element) {
            var form = element.form || element.closest('form');
            if (form && form.requestSubmit) form.requestSubmit();
            else element.dispatchEvent(
              new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', bubbles: true })
            );
          }
          function pageContentHeight() {
            var body = document.body;
            var html = document.documentElement;
            return Math.max(
              body ? body.scrollHeight : 0, body ? body.offsetHeight : 0,
              html ? html.clientHeight : 0, html ? html.scrollHeight : 0, html ? html.offsetHeight : 0
            );
          }
          function documentBounds(element) {
            var rect = element.getBoundingClientRect();
            return [
              Math.round(rect.left + (window.scrollX || 0)),
              Math.round(rect.top + (window.scrollY || 0)),
              Math.round(rect.width),
              Math.round(rect.height)
            ];
          }
          function fingerprintMatches(element, expect) {
            if (!expect) return true;
            if (expect.tag && String(element.tagName || '').toLowerCase() !== expect.tag) return false;
            var want = expect.at || [];
            if (want.length !== 4) return false;
            var now = documentBounds(element);
            for (var index = 0; index < 4; index++) {
              var delta = Math.abs(now[index] - Number(want[index]));
              if (!Number.isFinite(delta) || delta > REF_BOUND_TOLERANCE) return false;
            }
            return true;
          }
          function optionList(select) {
            return select.options || [];
          }
          function optionSummaries(select) {
            var options = optionList(select);
            var items = [];
            for (var index = 0; index < options.length && items.length < MAX_OPTION_ITEMS; index++) {
              items.push({
                text: cleanInline(options[index].textContent, 60),
                value: cleanInline(options[index].value, 60),
                selected: options[index].selected === true
              });
            }
            return { count: options.length, items: items, truncated: items.length < options.length };
          }
          function chooseOption(select, wanted) {
            var options = optionList(select);
            var needle = cleanInline(wanted, 120).toLowerCase();
            if (!needle) return null;
            var round;
            for (round = 0; round < 2; round++) {
              for (var index = 0; index < options.length && index < 400; index++) {
                var label = cleanInline(options[index].textContent, 120).toLowerCase();
                var value = String(options[index].value || '').toLowerCase();
                var hit = round === 0 ? (label === needle || value === needle) :
                  (label.indexOf(needle) >= 0 || (needle.indexOf(label) >= 0 && label.length > 1));
                if (hit) {
                  select.selectedIndex = index;
                  return options[index];
                }
              }
            }
            return null;
          }
          function optionLabels(select) {
            var options = optionList(select);
            var parts = [];
            for (var index = 0; index < options.length && index < MAX_OPTION_ITEMS; index++) {
              parts.push(cleanInline(options[index].textContent, 40) || '(空)');
            }
            if (options.length > parts.length) parts.push('…');
            return boundedString(parts.join(' / '), 200);
          }
          function stateValue(element) {
            var tag = String(element.tagName || '').toLowerCase();
            var type = String(element.getAttribute('type') || '').toLowerCase();
            if (tag === 'select') {
              var options = optionList(element);
              var chosen = element.selectedIndex >= 0 ? options[element.selectedIndex] : null;
              return chosen ? cleanInline(chosen.textContent || chosen.value, 120) : '';
            }
            if (tag === 'input' && (type === 'checkbox' || type === 'radio')) {
              return element.checked === true ? 'checked' : 'unchecked';
            }
            if (tag === 'input' && (type === 'password' || type === 'file')) {
              // 口令不回传给模型：它只需要知道"这里已经有 N 个字符"。
              var secret = String(element.value || '');
              return secret.length ? 'set:' + secret.length : '';
            }
            if (tag === 'input' || tag === 'textarea') return cleanInline(element.value, 120);
            if (element.isContentEditable) return cleanInline(element.textContent, 120);
            return '';
          }
          function compactLabel(element) {
            if (!element || !(element instanceof Element)) return '';
            var tag = String(element.tagName || 'element').toLowerCase();
            var id = element.id ? '#' + boundedString(element.id, 40) : '';
            var classes = element.classList ?
              boundedString(Array.prototype.slice.call(element.classList, 0, 3).join('.'), 60) : '';
            var name = cleanInline(element.getAttribute('aria-label'), 40) ||
              cleanInline(visibleText(element, 40, 80), 40);
            return boundedString(tag + id + (classes ? '.' + classes : '') +
              (name ? ' 「' + name + '」' : ''), 96);
          }
          function actionabilityCheck(element) {
            if (!element.isConnected || element.ownerDocument !== document) return { code: 'TARGET_DETACHED' };
            if (!visible(element)) return { code: 'TARGET_NOT_VISIBLE' };
            if (element.disabled === true || element.getAttribute('aria-disabled') === 'true' ||
                element.closest('[inert]')) return { code: 'TARGET_DISABLED' };
            if (window.getComputedStyle(element).pointerEvents === 'none') {
              return { code: 'TARGET_POINTER_DISABLED' };
            }
            var rect = element.getBoundingClientRect();
            var cx = rect.left + rect.width / 2;
            var cy = rect.top + rect.height / 2;
            if (cx < 0 || cy < 0 || cx > window.innerWidth || cy > window.innerHeight) {
              return { code: 'TARGET_OUTSIDE_VIEWPORT' };
            }
            var hit = document.elementFromPoint(cx, cy);
            if (hit === element || (hit && (element.contains(hit) || hit.contains(element)))) return null;
            return hit ? { code: 'TARGET_OCCLUDED', detail: compactLabel(hit) } : { code: 'TARGET_OCCLUDED' };
          }
          /**
           * 只判定、不拦：今天的"点一个被盖住的节点"是页面 JS 自己收得到事件的，
           * 硬性挡回去等于削掉代理本来做得到的一件事。默认把判定结果回给模型，
           * 要真拦下来得显式说 strict=true。
           */
          function actionabilityNote(element, strict) {
            var gate = actionabilityCheck(element);
            if (strict && gate) throw new Error(gate.code + (gate.detail ? ': ' + gate.detail : ''));
            if (!gate) return { checked: true };
            return {
              checked: true,
              code: gate.code,
              blocked_by: gate.detail || null,
              strict: strict === true
            };
          }
          function pageStamp() {
            var all = document.getElementsByTagName('*');
            return {
              url: boundedString(location.href, MAX_URL_CHARS),
              title: cleanInline(document.title, 160),
              ready_state: cleanInline(document.readyState, 20),
              node_count: Math.min(Number(all && all.length) || 0, MAX_STAMP_NODES),
              scroll_y: Math.round(window.scrollY || 0)
            };
          }
          function resolveTarget(selector, x, y, expect) {
            var target = null;
            if (expect) {
              var matches = selector ? document.querySelectorAll(selector) : [];
              if (matches.length !== 1) throw new Error('STALE_REF');
              target = matches[0];
              if (!target.isConnected || !fingerprintMatches(target, expect)) throw new Error('STALE_REF');
            } else if (selector) {
              target = document.querySelector(selector);
            } else if (Number.isFinite(x) && Number.isFinite(y)) {
              target = document.elementFromPoint(x, y);
            }
            if (!target) throw new Error('TARGET_NOT_FOUND');
            return target;
          }
          function markdownEscape(value) {
            return boundedString(value, 4000).replace(/([\\`*_[\]<>])/g, '\\${'$'}1');
          }
          function markdownState() {
            return {
              parts: [], remainingNodes: 8000, remainingChars: MAX_DOCUMENT_CHARS,
              visited: 0, deadline: Date.now() + 750, truncated: false
            };
          }
          function consumeNode(state) {
            state.visited++;
            state.remainingNodes--;
            if (state.remainingNodes < 0 || (state.visited % 64 === 0 && Date.now() > state.deadline)) {
              state.truncated = true;
              return false;
            }
            return true;
          }
          function emit(state, value) {
            if (state.remainingChars <= 0) {
              state.truncated = true;
              return;
            }
            var text = String(value || '');
            if (text.length > state.remainingChars) {
              text = text.slice(0, state.remainingChars);
              state.truncated = true;
            }
            state.parts.push(text);
            state.remainingChars -= text.length;
          }
          function renderTable(table, state) {
            var output = [];
            var rows = table.rows || [];
            for (var rowIndex = 0; rowIndex < rows.length && rowIndex < 60; rowIndex++) {
              if (!consumeNode(state)) break;
              var row = [];
              var cells = rows[rowIndex].cells || [];
              for (var cellIndex = 0; cellIndex < cells.length && cellIndex < 12; cellIndex++) {
                if (state.truncated || Date.now() > state.deadline) {
                  state.truncated = true;
                  break;
                }
                row.push(visibleText(cells[cellIndex], 300, 200, state.deadline).replace(/\|/g, '\\|'));
              }
              if (row.length) output.push(row);
            }
            if (!output.length) return;
            var width = Math.max.apply(null, output.map(function(row) { return row.length; }));
            output.forEach(function(row) { while (row.length < width) row.push(''); });
            emit(state, '\n\n| ' + output[0].join(' | ') + ' |\n');
            emit(state, '| ' + output[0].map(function() { return '---'; }).join(' | ') + ' |\n');
            for (var index = 1; index < output.length; index++) {
              emit(state, '| ' + output[index].join(' | ') + ' |\n');
            }
            emit(state, '\n');
          }
          function emitChildren(node, depth, state) {
            for (var index = 0; index < node.childNodes.length; index++) {
              if (state.truncated) break;
              emitMarkdown(node.childNodes[index], depth + 1, state);
            }
          }
          function emitMarkdown(node, depth, state) {
            if (!node || state.truncated || depth > 60 || !consumeNode(state)) return;
            if (node.nodeType === Node.TEXT_NODE) {
              var text = cleanInline(node.nodeValue, 2000);
              if (text) emit(state, markdownEscape(text) + ' ');
              return;
            }
            if (node.nodeType !== Node.ELEMENT_NODE || !visible(node)) return;
            var tag = String(node.tagName || '').toLowerCase();
            if (['script','style','noscript','template','svg','canvas','iframe','nav','form','button','input','textarea','select'].includes(tag)) return;
            if (/^h[1-6]$/.test(tag)) {
              emit(state, '\n\n' + '#'.repeat(Number(tag.substring(1))) + ' ');
              emit(state, markdownEscape(visibleText(node, 2000, 500, state.deadline)) + '\n\n');
              return;
            }
            if (tag === 'br') { emit(state, '\n'); return; }
            if (tag === 'hr') { emit(state, '\n\n---\n\n'); return; }
            if (tag === 'pre') {
              var pre = visibleText(node, 6000, 1200, state.deadline).replace(/```/g, '``\\`');
              if (pre) emit(state, '\n\n```\n' + pre + '\n```\n\n');
              return;
            }
            if (tag === 'code') {
              emit(state, '`' + visibleText(node, 1000, 300, state.deadline).replace(/`/g, '\\`') + '`');
              return;
            }
            if (tag === 'blockquote') {
              var quote = visibleText(node, 5000, 1200, state.deadline);
              if (quote) emit(state, '\n\n' + quote.split('\n').map(function(line) { return '> ' + line; }).join('\n') + '\n\n');
              return;
            }
            if (tag === 'table') { renderTable(node, state); return; }
            if (tag === 'a') {
              var label = visibleText(node, 600, 300, state.deadline) || cleanInline(node.getAttribute('aria-label'), 160);
              var href = absoluteUrl(node.getAttribute('href'));
              if (label) emit(state, href ? '[' + markdownEscape(label) + '](' + href + ')' : markdownEscape(label));
              return;
            }
            if (tag === 'img') {
              var alt = cleanInline(node.getAttribute('alt'), 200);
              if (alt) emit(state, '[图片：' + markdownEscape(alt) + ']');
              return;
            }
            if (tag === 'ul' || tag === 'ol') {
              emit(state, '\n\n');
              var number = 0;
              for (var itemIndex = 0; itemIndex < node.children.length && itemIndex < 200; itemIndex++) {
                if (state.truncated || Date.now() > state.deadline) {
                  state.truncated = true;
                  break;
                }
                var item = node.children[itemIndex];
                if (String(item.tagName || '').toLowerCase() !== 'li' || !visible(item)) continue;
                number++;
                emit(state, tag === 'ol' ? String(number) + '. ' : '- ');
                emitChildren(item, depth + 1, state);
                emit(state, '\n');
              }
              emit(state, '\n');
              return;
            }
            var isBlock = ['p','div','main','article','section','header','footer','aside','figure','figcaption','details','summary','dl','dt','dd'].includes(tag);
            if (isBlock) emit(state, '\n\n');
            emitChildren(node, depth, state);
            if (isBlock) emit(state, '\n\n');
          }
          function readableTarget() {
            var selectors = ['article','main','[role="main"]','.article','.post','.entry-content','.content'];
            var candidates = [];
            var seen = new Set();
            var deadline = Date.now() + 300;
            for (var selectorIndex = 0; selectorIndex < selectors.length && Date.now() <= deadline; selectorIndex++) {
              var matches;
              try { matches = document.querySelectorAll(selectors[selectorIndex]); } catch (_) { continue; }
              for (var index = 0; index < matches.length && index < 40 && candidates.length < 80; index++) {
                var item = matches[index];
                if (visible(item) && !seen.has(item)) {
                  seen.add(item);
                  candidates.push(item);
                }
              }
            }
            var best = null;
            var bestScore = -1;
            for (var candidateIndex = 0; candidateIndex < candidates.length && Date.now() <= deadline; candidateIndex++) {
              var score = visibleText(candidates[candidateIndex], 20000, 1000, deadline).length;
              if (score > bestScore) {
                best = candidates[candidateIndex];
                bestScore = score;
              }
            }
            return best || document.body || document.documentElement;
          }
          try {
            var value = (function() {
              $body
            })();
            return JSON.stringify({ ok: true, value: value === undefined ? null : value });
          } catch (error) {
            return JSON.stringify({
              ok: false,
              error: cleanInline(error && error.message ? error.message : 'SCRIPT_FAILED', 160)
            });
          }
        })();
        """.trimIndent()

    fun readable(offset: Int, maxChars: Int): String =
        """
        var target = readableTarget();
        if (!target || !visible(target)) throw new Error('TARGET_NOT_VISIBLE');
        var state = markdownState();
        emitMarkdown(target, 0, state);
        var markdown = cleanBlock(state.parts.join(''), MAX_DOCUMENT_CHARS);
        var total = markdown.length;
        var start = Math.min($offset, total);
        var end = Math.min(start + $maxChars, total);
        return {
          text: markdown.slice(start, end),
          text_length: total,
          returned_chars: end - start,
          offset: start,
          ...(end < total ? { next_offset: end } : {}),
          truncated: end < total || state.truncated,
          source_truncated: state.truncated,
          visited_nodes: state.visited,
          selector_used: selectorFor(target),
          language: cleanInline(document.documentElement.lang, 32) || null,
          canonical_url: (function() {
            var item = document.querySelector('link[rel="canonical"]');
            return item ? absoluteUrl(item.getAttribute('href')) : null;
          })(),
          stamp: pageStamp()
        };
        """.trimIndent()

    fun text(selector: String?, offset: Int, maxChars: Int): String {
        val selectorLiteral = selector?.let(JSONObject::quote) ?: "null"
        return """
        var selector = $selectorLiteral;
        var target = null;
        if (selector) {
          var matches = document.querySelectorAll(selector);
          for (var index = 0; index < matches.length && index < 2000; index++) {
            if (visible(matches[index])) { target = matches[index]; break; }
          }
        } else {
          target = document.body || document.documentElement;
        }
        if (!target || !visible(target)) throw new Error('TARGET_NOT_VISIBLE');
        var collected = collectVisibleText(target, MAX_DOCUMENT_CHARS, 12000);
        var value = collected.text;
        var total = value.length;
        var start = Math.min($offset, total);
        var end = Math.min(start + $maxChars, total);
        return {
          text: value.slice(start, end),
          text_length: total,
          returned_chars: end - start,
          offset: start,
          ...(end < total ? { next_offset: end } : {}),
          truncated: end < total || collected.truncated,
          source_truncated: collected.truncated,
          visited_nodes: collected.nodes,
          selector_used: selector || selectorFor(target),
          stamp: pageStamp()
        };
        """.trimIndent()
    }

    fun findElements(selector: String?, offset: Int): String {
        val selectorLiteral = JSONObject.quote(
            selector ?: "a,button,input,textarea,select,[role=\"button\"],[role=\"link\"],[contenteditable=\"true\"],[tabindex]"
        )
        return """
        var selector = $selectorLiteral;
        var start = $offset;
        var matches = document.querySelectorAll(selector);
        if (start > matches.length) start = matches.length;
        var elements = [];
        var scanned = 0;
        var shown = 0;
        var deadline = Date.now() + 500;
        for (var index = start; index < matches.length && index < start + 200 && elements.length < 16 && Date.now() <= deadline; index++) {
          scanned++;
          var item = describe(matches[index], deadline, true);
          if (item.visible) shown++;
          elements.push(item);
        }
        var consumed = start + scanned;
        var hasMore = consumed < matches.length;
        return {
          selector_used: selector,
          element_count: elements.length,
          element_offset: start,
          ...(hasMore ? { next_element_offset: consumed } : {}),
          has_more_elements: hasMore,
          scanned_elements: scanned,
          visible_elements: shown,
          matched_elements: matches.length,
          truncated: hasMore,
          elements: elements,
          stamp: pageStamp()
        };
        """.trimIndent()
    }

    fun click(selector: String?, x: Int?, y: Int?, expect: JSONObject?, strict: Boolean): String =
        targeted(selector, x, y, expect, strict) +
            """
            target.scrollIntoView({ block: 'center', inline: 'center' });
            var note = actionabilityNote(target, strict);
            var rect = target.getBoundingClientRect();
            var cx = rect.left + rect.width / 2;
            var cy = rect.top + rect.height / 2;
            ['mousemove','mouseover','mousedown','mouseup'].forEach(function(kind) {
              target.dispatchEvent(new MouseEvent(kind, { bubbles: true, cancelable: true, clientX: cx, clientY: cy }));
            });
            target.click();
            return { matched_element: describe(target), actionability: note };
            """.trimIndent()

    fun type(
        selector: String?,
        x: Int?,
        y: Int?,
        expect: JSONObject?,
        text: String,
        submit: Boolean,
        strict: Boolean,
    ): String =
        targeted(selector, x, y, expect, strict) +
            """
            var value = ${JSONObject.quote(text)};
            var tag = String(target.tagName || '').toLowerCase();
            if (tag === 'select') {
              var chosen = chooseOption(target, value);
              if (!chosen) throw new Error('OPTION_NOT_FOUND: ' + optionLabels(target));
              target.dispatchEvent(new Event('change', { bubbles: true }));
              target.dispatchEvent(new Event('input', { bubbles: true }));
              if ($submit) submitFrom(target);
              return {
                matched_element: describe(target),
                selected_option: cleanInline(chosen.textContent, 120),
                submitted: $submit
              };
            }
            if (!editable(target)) throw new Error('TARGET_NOT_EDITABLE');
            target.scrollIntoView({ block: 'center', inline: 'center' });
            var note = actionabilityNote(target, strict);
            target.focus();
            if (target.isContentEditable) {
              target.textContent = value;
            } else {
              var prototype = target.tagName.toLowerCase() === 'textarea' ?
                window.HTMLTextAreaElement.prototype : window.HTMLInputElement.prototype;
              var setter = Object.getOwnPropertyDescriptor(prototype, 'value');
              if (setter && setter.set) setter.set.call(target, value); else target.value = value;
            }
            target.dispatchEvent(new InputEvent('input', { bubbles: true, inputType: 'insertText', data: null }));
            target.dispatchEvent(new Event('change', { bubbles: true }));
            if ($submit) submitFrom(target);
            return {
              matched_element: describe(target),
              typed_chars: value.length,
              value_after: stateValue(target),
              actionability: note,
              submitted: $submit
            };
            """.trimIndent()

    fun scroll(selector: String?, direction: String, amount: Int): String {
        val selectorLiteral = selector?.let(JSONObject::quote) ?: "null"
        return """
        var selector = $selectorLiteral;
        var delta = ${if (direction == "up") -amount else amount};
        function readScrollTop(el, isDoc) {
          if (!isDoc) return el.scrollTop || 0;
          return window.scrollY || (document.scrollingElement ? document.scrollingElement.scrollTop : 0) ||
            (document.documentElement ? document.documentElement.scrollTop : 0) ||
            (document.body ? document.body.scrollTop : 0) || 0;
        }
        function readMetrics(el, isDoc) {
          var se = isDoc ? (document.scrollingElement || document.documentElement || document.body) : el;
          var sh = se ? (se.scrollHeight || 0) : 0;
          var ch = isDoc ? (window.innerHeight || (se ? se.clientHeight : 0) || 0) : (se ? (se.clientHeight || 0) : 0);
          return { scrollHeight: sh, clientHeight: ch, maxScroll: Math.max(0, sh - ch) };
        }
        function applyInstantScroll(el, isDoc, before, offset) {
          if (isDoc) {
            try { window.scrollBy({ left: 0, top: offset, behavior: 'instant' }); }
            catch (_) { window.scrollBy(0, offset); }
            var afterWin = readScrollTop(el, true);
            if (Math.abs(afterWin - before) < 0.5) {
              var se = document.scrollingElement || document.documentElement || document.body;
              if (se) se.scrollTop = Math.max(0, before + offset);
            }
            return readScrollTop(el, true);
          } else {
            try { el.scrollBy({ left: 0, top: offset, behavior: 'instant' }); }
            catch (_) { el.scrollTop = Math.max(0, before + offset); }
            var afterEl = el.scrollTop || 0;
            if (Math.abs(afterEl - before) < 0.5) {
              el.scrollTop = Math.max(0, before + offset);
            }
            return el.scrollTop || 0;
          }
        }
        function findPrimaryInnerScroller() {
          var vh = window.innerHeight || 600;
          var best = null;
          var bestArea = 0;
          var nodes = document.querySelectorAll('main, section, article, div');
          var deadline = Date.now() + 120;
          for (var i = 0; i < nodes.length && i < 600 && Date.now() <= deadline; i++) {
            var n = nodes[i];
            if (n.scrollHeight <= n.clientHeight + 20) continue;
            var st = window.getComputedStyle(n);
            if (st.overflowY !== 'auto' && st.overflowY !== 'scroll') continue;
            var r = n.getBoundingClientRect();
            if (r.height < vh * 0.35 || r.width < 120) continue;
            var area = r.width * r.height;
            if (area > bestArea) { bestArea = area; best = n; }
          }
          return best;
        }
        var target = selector ? document.querySelector(selector) : (document.scrollingElement || document.documentElement || document.body);
        if (!target || (selector && !visible(target))) throw new Error('TARGET_NOT_VISIBLE');
        var documentTarget = !selector && (target === document.scrollingElement || target === document.documentElement || target === document.body);
        var metrics = readMetrics(target, documentTarget);
        var before = readScrollTop(target, documentTarget);
        var after = applyInstantScroll(target, documentTarget, before, delta);
        if (documentTarget && Math.abs(after - before) < 0.5 && metrics.maxScroll < 2) {
          var inner = findPrimaryInnerScroller();
          if (inner) {
            target = inner;
            documentTarget = false;
            metrics = readMetrics(target, false);
            before = readScrollTop(target, false);
            after = applyInstantScroll(target, false, before, delta);
          }
        }
        var moved = Math.abs(after - before) >= 0.5;
        return {
          selector_used: selector || selectorFor(target),
          direction: ${JSONObject.quote(direction)},
          amount: $amount,
          before: Math.round(before),
          after: Math.round(after),
          moved: moved,
          max_scroll: Math.round(metrics.maxScroll),
          at_top: after <= 1,
          at_bottom: after >= Math.max(0, metrics.maxScroll - 1)
        };
        """.trimIndent()
    }

    fun pageInfo(): String =
        """
        var canonical = document.querySelector('link[rel="canonical"]');
        var passwordFields = document.querySelectorAll('input[type="password"]');
        var visiblePasswords = 0;
        for (var passIndex = 0; passIndex < passwordFields.length && passIndex < 40; passIndex++) {
          if (visible(passwordFields[passIndex])) visiblePasswords++;
        }
        var frameNodes = document.querySelectorAll('iframe, frame');
        var frames = [];
        for (var frameIndex = 0; frameIndex < frameNodes.length && frames.length < 16; frameIndex++) {
          var frameNode = frameNodes[frameIndex];
          var frameRect = frameNode.getBoundingClientRect();
          var readable = false;
          try { readable = !!frameNode.contentDocument; } catch (ignored) { readable = false; }
          frames.push({
            src: absoluteUrl(frameNode.getAttribute('src')),
            title: cleanInline(frameNode.getAttribute('title'), 80) || null,
            x: Math.round(frameRect.left),
            y: Math.round(frameRect.top),
            width: Math.round(frameRect.width),
            height: Math.round(frameRect.height),
            visible: visible(frameNode),
            same_origin_readable: readable
          });
        }
        return {
          viewport_width: window.innerWidth,
          viewport_height: window.innerHeight,
          content_width: Math.min(200000, Math.max(document.body ? document.body.scrollWidth : 0, document.documentElement.scrollWidth)),
          content_height: Math.min(200000, Math.max(document.body ? document.body.scrollHeight : 0, document.documentElement.scrollHeight)),
          scroll_x: window.scrollX || 0,
          scroll_y: window.scrollY || 0,
          language: cleanInline(document.documentElement.lang, 32) || null,
          canonical_url: canonical ? absoluteUrl(canonical.getAttribute('href')) : null,
          password_fields: visiblePasswords,
          frame_count: frameNodes.length,
          frames_truncated: frameNodes.length > frames.length,
          frames: frames
        };
        """.trimIndent()

    /**
     * 等一个选择器出现。`state` 决定"等到才算"的口径：
     * visible（默认，看得见才算）、attached（在 DOM 里就行）、enabled（看得见且没禁用）。
     */
    fun selectorState(selector: String, state: String): String =
        """
        var matches = document.querySelectorAll(${JSONObject.quote(selector)});
        var target = null;
        for (var index = 0; index < matches.length && index < 2000; index++) {
          if (visible(matches[index])) { target = matches[index]; break; }
        }
        var ready = ${JSONObject.quote(state)};
        var found = ready === 'attached' ? matches.length > 0 :
          (ready === 'enabled' ? (!!target && enabled(target)) : !!target);
        return {
          found: found,
          visible: !!target,
          enabled: target ? enabled(target) : false,
          matched_elements: matches.length,
          state: ready
        };
        """.trimIndent()

    /** 单独取一次页面指纹，用于「这一步做完之后页面到底变了没有」。 */
    fun pageStamp(): String = "return pageStamp();"

    private fun targeted(selector: String?, x: Int?, y: Int?, expect: JSONObject?, strict: Boolean): String {
        val selectorLiteral = selector?.let(JSONObject::quote) ?: "null"
        val xLiteral = x?.toString() ?: "null"
        val yLiteral = y?.toString() ?: "null"
        val expectLiteral = expect?.toString() ?: "null"
        return "var target = resolveTarget($selectorLiteral, $xLiteral, $yLiteral, $expectLiteral);\n" +
            "var strict = ${if (strict) "true" else "false"};\n"
    }
}
