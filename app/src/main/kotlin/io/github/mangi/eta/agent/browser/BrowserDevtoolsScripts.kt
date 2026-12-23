package io.github.mangi.eta.agent.browser

import org.json.JSONObject

/**
 * 面向 Agent 的 F12：页面内控制台与网络钩子，以及查询脚本。
 *
 * 安装脚本在支持 document-start 的 WebView 里先于页面脚本注入，再在 onPageStarted 与
 * onPageFinished 各补一次，靠 `__etaDevtools` 去重；
 * 控制台只留最近 [CONSOLE_LIMIT] 条，网络只留最近 [NETWORK_LIMIT] 条元数据，
 * 响应正文另存 [BODY_LIMIT] 份、每份最多 [BODY_CHARS] 字——页面自己的日志不能把模型上下文撑破。
 * 超过 [BODY_MAX_BYTES] 或明确是媒体/二进制的响应不解码成文本，只记下跳过原因。
 * 钩子只在主页面的 window 上生效：iframe 里的请求与日志不在这里（跨域时本来也读不到）。
 */
internal object BrowserDevtoolsScripts {
    const val CONSOLE_LIMIT = 200
    const val NETWORK_LIMIT = 100
    const val BODY_LIMIT = 20
    const val BODY_CHARS = 8_192
    const val BODY_MAX_BYTES = 1_000_000
    const val MEDIA_DEFAULT_LIMIT = 30
    const val MEDIA_MAX_LIMIT = 50
    const val BLOB_ITEM_LIMIT = 12
    const val BLOB_KEEP_BYTES = 32L * 1024 * 1024
    const val BLOB_KEEP_TOTAL_BYTES = 64L * 1024 * 1024
    const val BLOB_TOTAL_BYTES = 512L * 1024 * 1024

    /**
     * 安装控制台、fetch 与 XHR 钩子。幂等；任何一步失败都不影响页面本身。
     *
     * 用 `window.fetch = function` 包一层而不是替换成同一函数：页面可能检查 fetch 的行为、
     * 也可能在事件里调用自己的包装；这里只旁听，不改变参数与返回值。
     */
    fun install(): String =
        """
        (function () {
          try {
            if (window.__etaDevtools && window.__etaDevtools.installed) return;
            var dt = window.__etaDevtools = {
              version: 1,
              installed: false,
              console: [],
              net: [],
              bodies: {},
              bodyOrder: [],
              nextConsole: 1,
              nextNet: 1,
              consoleLimit: $CONSOLE_LIMIT,
              netLimit: $NETWORK_LIMIT,
              bodyLimit: $BODY_LIMIT,
              bodyChars: $BODY_CHARS,
              bodyMaxBytes: $BODY_MAX_BYTES,
              blobs: {},
              blobOrder: [],
              blobBytes: 0,
              blobKeptBytes: 0,
              blobItemLimit: $BLOB_ITEM_LIMIT,
              blobKeepBytes: $BLOB_KEEP_BYTES,
              blobKeepTotalBytes: $BLOB_KEEP_TOTAL_BYTES,
              blobTotalBytes: $BLOB_TOTAL_BYTES,
              mediaById: {},
              mediaIndex: {},
              nextMedia: 1,
              blobExports: {}
            };

            function limitText(value, max) {
              var text = String(value == null ? '' : value);
              return text.length > max ? text.slice(0, max) : text;
            }
            var SECRET_KEY = /(pass(word|wd)?|pwd|token|secret|api[-_]?key|authorization|cookie|session(id)?|credential|one[-_]?time[-_]?code|otp)/i;
            function redactText(value) {
              var text = String(value == null ? '' : value);
              try {
                text = text.replace(/("(?:[^"\\]|\\.)*")\s*:\s*("(?:[^"\\]|\\.)*"|[^,}\]]+)/g,
                  function (match, key, valueText) {
                    return SECRET_KEY.test(key) ? key + ': "[REDACTED]"' : match;
                  });
                text = text.replace(/([?&;])([^=&#\s]+)=([^&#\s]*)/g, function (match, lead, key, valueText) {
                  return SECRET_KEY.test(key) ? lead + key + '=[REDACTED]' : match;
                });
                text = text.replace(/\beyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{5,}\b/g, '[REDACTED_JWT]');
                text = text.replace(/\bBearer\s+[A-Za-z0-9._~+\/-]{12,}=*/gi, 'Bearer [REDACTED]');
                text = text.replace(/\b(access_token|refresh_token|id_token|sessionid|jsessionid|api[_-]?key|client_secret|x-api-key)\s*[:=]\s*[^\s&,;"']+/gi,
                  function (match, key) { return key + '=[REDACTED]'; });
              } catch (ignored) {}
              return text;
            }
            function redactUrl(value) {
              var raw = String(value == null ? '' : value);
              try {
                var parsed = new URL(raw, location.href);
                var changed = false;
                parsed.searchParams.forEach(function (paramValue, paramKey) {
                  if (SECRET_KEY.test(paramKey)) {
                    parsed.searchParams.set(paramKey, '[REDACTED]');
                    changed = true;
                  }
                });
                if (parsed.password) {
                  parsed.password = '[REDACTED]';
                  changed = true;
                }
                if (parsed.hash) {
                  var redactedHash = redactText(parsed.hash);
                  if (redactedHash !== parsed.hash) {
                    parsed.hash = redactedHash.indexOf('#') === 0 ? redactedHash : '#' + redactedHash;
                    changed = true;
                  }
                }
                return changed ? parsed.href : raw;
              } catch (error) {
                return redactText(raw);
              }
            }
            function isSensitiveInput(node) {
              if (!node || !node.tagName) return false;
              var tag = String(node.tagName).toLowerCase();
              if (tag !== 'input' && tag !== 'textarea') return false;
              var type = String(node.type || '').toLowerCase();
              if (type === 'password' || type === 'hidden') return true;
              var autocomplete = String(node.getAttribute('autocomplete') || '').toLowerCase();
              if (autocomplete.indexOf('password') >= 0 || autocomplete.indexOf('one-time-code') >= 0) return true;
              var hint = String(node.getAttribute('name') || '') + ' ' + String(node.id || '');
              return SECRET_KEY.test(hint);
            }
            function redactValue(value, depth, seen) {
              if (depth > 4) return '[深度截断]';
              if (value == null) return value;
              var kind = typeof value;
              if (kind === 'string') return redactText(value);
              if (kind !== 'object') return value;
              if (seen.indexOf(value) >= 0) return '[循环引用]';
              seen.push(value);
              var output;
              if (Array.isArray(value)) {
                output = value.slice(0, 50).map(function (item) { return redactValue(item, depth + 1, seen); });
              } else {
                output = {};
                var keys = Object.keys(value);
                for (var index = 0; index < keys.length && index < 50; index++) {
                  var key = keys[index];
                  output[key] = SECRET_KEY.test(key) ? '[REDACTED]' : redactValue(value[key], depth + 1, seen);
                }
                if (keys.length > 50) output['…'] = '还有 ' + (keys.length - 50) + ' 个键';
              }
              seen.pop();
              return output;
            }
            function argText(value) {
              try {
                if (typeof value === 'string') return value;
                if (value instanceof Error) return value.stack || String(value);
                if (typeof value === 'object') {
                  var encoded = JSON.stringify(value);
                  return encoded === undefined ? String(value) : encoded;
                }
                return String(value);
              } catch (error) {
                return String(value);
              }
            }
            function addConsole(level, message) {
              if (!message) return null;
              var entry = {
                id: dt.nextConsole++,
                level: level,
                at: Date.now(),
                message: limitText(redactText(message), 600)
              };
              dt.console.push(entry);
              while (dt.console.length > dt.consoleLimit) dt.console.shift();
              return entry;
            }
            function absoluteUrl(value) {
              try {
                return limitText(redactUrl(new URL(String(value), location.href).href), 500);
              } catch (error) {
                return limitText(redactUrl(value), 500);
              }
            }
            function isHttp(url) {
              return /^https?:/i.test(url);
            }
            function addNetwork(entry) {
              entry.id = dt.nextNet++;
              dt.net.push(entry);
              while (dt.net.length > dt.netLimit) dt.net.shift();
              return entry;
            }
            function contentTypeOf(value) {
              return limitText(String(value || '').split(';')[0], 80);
            }
            function bodySkipReason(type, length) {
              var size = Number(length);
              if (isFinite(size) && size > dt.bodyMaxBytes) return 'large';
              var value = String(type || '').toLowerCase();
              if (!value || value === 'image/svg+xml') return '';
              if (/^(video|audio|image|font)\//.test(value)) return 'binary';
              if (/^application\/(pdf|zip|gzip|x-7z-compressed|x-rar-compressed|x-tar|octet-stream)/.test(value)) return 'binary';
              return '';
            }
            function actualUrl(value) {
              try {
                return limitText(new URL(String(value), location.href).href, 2000);
              } catch (error) {
                return limitText(String(value == null ? '' : value), 2000);
              }
            }
            function mediaKind(type, url) {
              var value = String(type || '').toLowerCase().split(';')[0].trim();
              if (/^video\//.test(value)) return 'video';
              if (/^audio\//.test(value)) return 'audio';
              if (value === 'application/vnd.apple.mpegurl' || value === 'application/x-mpegurl' ||
                  value === 'audio/mpegurl') return 'hls';
              if (value === 'application/dash+xml') return 'dash';
              var path = '';
              try { path = new URL(String(url || ''), location.href).pathname.toLowerCase(); }
              catch (error) { path = String(url || '').toLowerCase().split('?')[0]; }
              if (/\.m3u8$/.test(path)) return 'hls';
              if (/\.mpd$/.test(path)) return 'dash';
              if (/\.(mp4|m4v|webm|mkv|mov|flv|avi|wmv)$/.test(path)) return 'video';
              if (/\.(mp3|m4a|aac|ogg|oga|opus|flac|wav|wma)$/.test(path)) return 'audio';
              if (/\.ts$/.test(path)) return 'segment';
              return '';
            }
            function mediaName(rawUrl, type, kind) {
              var extension = ({ video: 'mp4', audio: 'm4a', hls: 'm3u8', dash: 'mpd', segment: 'ts' })[kind] || '';
              var text = String(rawUrl || '');
              try {
                var path = new URL(text, location.href).pathname;
                var last = path.substring(path.lastIndexOf('/') + 1);
                last = decodeURIComponent(last);
                if (last) {
                  if (last.indexOf('.') < 0 && extension) last += '.' + extension;
                  return limitText(redactText(last), 120);
                }
              } catch (ignored) {}
              var tail = text.replace(/[^a-z0-9]/gi, '').slice(-8);
              return (kind || 'media') + '-' + tail + (extension ? '.' + extension : '');
            }
            function rememberMedia(rawUrl, type, source, extra) {
              var actual = String(rawUrl == null ? '' : rawUrl);
              if (!/^(https?:|blob:)/i.test(actual)) return null;
              var kind = mediaKind(type, actual);
              if (!kind) return null;
              var id = dt.mediaIndex[actual];
              if (id == null) {
                id = dt.nextMedia++;
                dt.mediaIndex[actual] = id;
              }
              var item = dt.mediaById[id];
              if (!item) {
                item = {
                  id: id, url: actual, type: '', kind: kind, sources: [],
                  size: null, name: '', blob: false, segmented: false, title: ''
                };
                dt.mediaById[id] = item;
              }
              var normalizedType = contentTypeOf(type);
              if (normalizedType) item.type = normalizedType;
              if (kind) item.kind = kind;
              if (!item.name) item.name = mediaName(actual, normalizedType, kind);
              if (source && item.sources.indexOf(source) < 0) item.sources.push(source);
              if (extra) {
                if (extra.size != null && extra.size >= 0) item.size = extra.size;
                if (extra.blob) item.blob = true;
                if (extra.name) item.name = limitText(redactText(extra.name), 120);
                if (extra.title) item.title = limitText(redactText(extra.title), 120);
              }
              if (kind === 'hls' || kind === 'dash' || kind === 'segment') item.segmented = true;
              return item;
            }

            function attachBody(entry, text, type) {
              if (text == null) return;
              var body = redactText(String(text));
              var truncated = body.length > dt.bodyChars;
              if (truncated) body = body.slice(0, dt.bodyChars);
              dt.bodies[entry.id] = {
                text: body,
                type: contentTypeOf(type),
                truncated: truncated,
                bytes: body.length
              };
              dt.bodyOrder.push(entry.id);
              while (dt.bodyOrder.length > dt.bodyLimit) {
                var dropped = dt.bodyOrder.shift();
                delete dt.bodies[dropped];
              }
            }

            ['log', 'info', 'warn', 'error', 'debug'].forEach(function (level) {
              var original = console[level];
              if (typeof original !== 'function') return;
              console[level] = function () {
                try {
                  var parts = Array.prototype.map.call(arguments, argText);
                  addConsole(level, parts.join(' '));
                } catch (ignored) {}
                return original.apply(console, arguments);
              };
            });
            window.addEventListener('error', function (event) {
              try {
                var message = event && event.message ? event.message : '脚本错误';
                var entry = addConsole('error', message);
                if (entry && event) {
                  if (event.filename) entry.source = limitText(event.filename, 200);
                  if (event.lineno) entry.line = event.lineno;
                }
              } catch (ignored) {}
            });
            window.addEventListener('unhandledrejection', function (event) {
              try {
                addConsole('error', '未处理的 Promise 拒绝: ' + argText(event && event.reason));
              } catch (ignored) {}
            });

            if (typeof window.fetch === 'function') {
              var nativeFetch = window.fetch;
              window.fetch = function (input, init) {
                var method = 'GET';
                var url = '';
                try {
                  if (typeof Request !== 'undefined' && input instanceof Request) {
                    url = input.url;
                    method = input.method || 'GET';
                  } else {
                    url = String(input);
                  }
                  if (init && init.method) method = String(init.method);
                } catch (ignored) {}
                var rawUrl = actualUrl(url);
                url = limitText(redactUrl(rawUrl), 500);
                var entry = null;
                if (isHttp(rawUrl)) {
                  entry = addNetwork({
                    kind: 'fetch', method: method.toUpperCase(), url: url, actual: rawUrl, start: Date.now(),
                    status: null, ok: false, duration: null, bytes: null, type: '', error: null
                  });
                }
                var pending;
                try {
                  pending = nativeFetch.apply(this, arguments);
                } catch (error) {
                  if (entry) {
                    entry.error = limitText(error && error.message ? error.message : error, 200);
                    entry.duration = Date.now() - entry.start;
                  }
                  throw error;
                }
                if (!entry) return pending;
                return pending.then(function (response) {
                  entry.status = response.status;
                  entry.ok = response.ok;
                  entry.duration = Date.now() - entry.start;
                  try { entry.type = contentTypeOf(response.headers.get('content-type')); } catch (ignored) {}
                  try {
                    if (response.type === 'opaque') {
                      entry.body_skipped = 'opaque';
                    } else {
                      var skip = bodySkipReason(entry.type, response.headers.get('content-length'));
                      if (skip) {
                        entry.body_skipped = skip;
                      } else if (response.clone) {
                        response.clone().text().then(function (text) {
                          attachBody(entry, text, entry.type);
                        }, function () {});
                      }
                    }
                  } catch (ignored) {}
                  return response;
                }, function (error) {
                  entry.error = limitText(error && error.message ? error.message : error, 200);
                  entry.duration = Date.now() - entry.start;
                  throw error;
                });
              };
            }

            var XHR = window.XMLHttpRequest;
            if (XHR && XHR.prototype && XHR.prototype.open && XHR.prototype.send) {
              var nativeOpen = XHR.prototype.open;
              var nativeSend = XHR.prototype.send;
              XHR.prototype.open = function (method, url) {
                try {
                  var rawUrl = actualUrl(url);
                  this.__etaRequest = {
                    method: limitText(method || 'GET', 16).toUpperCase(),
                    url: limitText(redactUrl(rawUrl), 500),
                    actual: rawUrl,
                    start: 0
                  };
                } catch (ignored) {}
                return nativeOpen.apply(this, arguments);
              };
              XHR.prototype.send = function () {
                var xhr = this;
                var meta = xhr.__etaRequest;
                if (meta && isHttp(meta.url)) {
                  meta.start = Date.now();
                  var entry = addNetwork({
                    kind: 'xhr', method: meta.method, url: meta.url, actual: meta.actual || meta.url,
                    start: meta.start, status: null, ok: false, duration: null, bytes: null,
                    type: '', error: null
                  });
                  xhr.addEventListener('loadend', function () {
                    entry.status = xhr.status;
                    entry.ok = xhr.status >= 200 && xhr.status < 300;
                    entry.duration = Date.now() - meta.start;
                    try { entry.type = contentTypeOf(xhr.getResponseHeader('content-type')); } catch (ignored) {}
                    try {
                      var skip = bodySkipReason(entry.type, xhr.getResponseHeader('content-length'));
                      if (skip) {
                        entry.body_skipped = skip;
                      } else if (xhr.responseType === '' || xhr.responseType === 'text') {
                        attachBody(entry, xhr.responseText, entry.type);
                      } else if (xhr.responseType === 'json' && xhr.response != null) {
                        attachBody(entry, JSON.stringify(xhr.response), entry.type);
                      }
                    } catch (ignored) {}
                    if (xhr.status === 0 && !entry.error) entry.error = '请求未完成（被取消、被拦截或连接失败）';
                  });
                }
                return nativeSend.apply(this, arguments);
              };
            }
            // Blob URL 是页面自己创造的文件句柄：记下大小与类型，并在预算内保留对象，
            // 这样页面 revoke 之后仍有机会把用户刚生成的内容落盘。超过预算只留元数据。
            try {
              var blobTargets = [URL];
              if (window.webkitURL && window.webkitURL !== URL) blobTargets.push(window.webkitURL);
              blobTargets.forEach(function (target) {
                if (!target || typeof target.createObjectURL !== 'function' || target.__etaBlobHooked) return;
                target.__etaBlobHooked = true;
                var nativeCreate = target.createObjectURL;
                var nativeRevoke = target.revokeObjectURL;
                target.createObjectURL = function (blob) {
                  var url = nativeCreate.apply(target, arguments);
                  try {
                    if (blob && typeof blob.size === 'number') {
                      var entry = {
                        url: url, size: blob.size, type: contentTypeOf(blob.type),
                        at: Date.now(), revoked: false, blob: null
                      };
                      if (blob.size <= dt.blobKeepBytes &&
                          dt.blobKeptBytes + blob.size <= dt.blobKeepTotalBytes) {
                        entry.blob = blob;
                        dt.blobKeptBytes += blob.size;
                      }
                      dt.blobs[url] = entry;
                      dt.blobOrder.push(url);
                      dt.blobBytes += blob.size;
                      rememberMedia(url, blob.type, 'blob', { size: blob.size, blob: true });
                      while (dt.blobOrder.length > dt.blobItemLimit || dt.blobBytes > dt.blobTotalBytes) {
                        var oldest = dt.blobOrder.shift();
                        var dropped = dt.blobs[oldest];
                        if (!dropped) continue;
                        dt.blobBytes -= dropped.size || 0;
                        if (dropped.blob) dt.blobKeptBytes -= dropped.size || 0;
                        delete dt.blobs[oldest];
                      }
                    }
                  } catch (ignored) {}
                  return url;
                };
                if (typeof nativeRevoke === 'function') {
                  target.revokeObjectURL = function (url) {
                    try { if (dt.blobs[url]) dt.blobs[url].revoked = true; } catch (ignored) {}
                    return nativeRevoke.apply(target, arguments);
                  };
                }
              });
            } catch (ignored) {}

            dt.redactText = redactText;
            dt.redactValue = redactValue;
            dt.redactUrl = redactUrl;
            dt.isSensitiveInput = isSensitiveInput;
            dt.absoluteUrl = absoluteUrl;
            dt.limitText = limitText;
            dt.rememberMedia = rememberMedia;

            // 凭据隔离：页面正常运行时行为不变；只有代理执行脚本/操作期间（__etaDevtoolsGuard）
            // 才拒绝读写。用户授权也不能解除这条，登录与账号安全只能交给用户本人。
            try {
              var cookieDescriptor = Object.getOwnPropertyDescriptor(Document.prototype, 'cookie');
              if (cookieDescriptor && cookieDescriptor.get && cookieDescriptor.set) {
                Object.defineProperty(Document.prototype, 'cookie', {
                  configurable: true,
                  get: function () {
                    if (window.__etaDevtoolsGuard) throw new Error('FORBIDDEN: 凭据不能由代理读取');
                    return cookieDescriptor.get.call(this);
                  },
                  set: function (value) {
                    if (window.__etaDevtoolsGuard) throw new Error('FORBIDDEN: 凭据不能由代理写入');
                    cookieDescriptor.set.call(this, value);
                  }
                });
              }
            } catch (ignored) {}
            try {
              var valueDescriptor = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value');
              if (valueDescriptor && valueDescriptor.get && valueDescriptor.set) {
                Object.defineProperty(HTMLInputElement.prototype, 'value', {
                  configurable: true,
                  get: function () {
                    if (window.__etaDevtoolsGuard && isSensitiveInput(this)) {
                      throw new Error('FORBIDDEN: 凭据不能由代理读取');
                    }
                    return valueDescriptor.get.call(this);
                  },
                  set: function (value) {
                    if (window.__etaDevtoolsGuard && isSensitiveInput(this)) {
                      throw new Error('FORBIDDEN: 密码与凭据字段只能由用户填写');
                    }
                    valueDescriptor.set.call(this, value);
                  }
                });
              }
            } catch (ignored) {}
            try {
              var nativeLocalStorage = window.localStorage;
              var nativeSessionStorage = window.sessionStorage;
              Object.defineProperty(window, 'localStorage', {
                configurable: true,
                get: function () {
                  if (window.__etaDevtoolsGuard) throw new Error('FORBIDDEN: 本地存储不能由代理读取');
                  return nativeLocalStorage;
                },
                set: function (value) {
                  if (window.__etaDevtoolsGuard) throw new Error('FORBIDDEN: 本地存储不能由代理写入');
                  return value;
                }
              });
              Object.defineProperty(window, 'sessionStorage', {
                configurable: true,
                get: function () {
                  if (window.__etaDevtoolsGuard) throw new Error('FORBIDDEN: 会话存储不能由代理读取');
                  return nativeSessionStorage;
                },
                set: function (value) {
                  if (window.__etaDevtoolsGuard) throw new Error('FORBIDDEN: 会话存储不能由代理写入');
                  return value;
                }
              });
            } catch (ignored) {}
            try {
              var credentialsDescriptor = Object.getOwnPropertyDescriptor(Navigator.prototype, 'credentials');
              if (credentialsDescriptor && credentialsDescriptor.get) {
                Object.defineProperty(Navigator.prototype, 'credentials', {
                  configurable: true,
                  get: function () {
                    if (window.__etaDevtoolsGuard) throw new Error('FORBIDDEN: 凭据管理接口不开放给代理');
                    return credentialsDescriptor.get.call(this);
                  }
                });
              }
            } catch (ignored) {}
            dt.installed = true;
          } catch (error) {
            window.__etaDevtools = null;
          }
        })();
        """.trimIndent()

    /** 读控制台：按级别与 id 过滤，只给最近的 [limit] 条，仍按时间正序。 */
    fun consoleEntries(level: String, sinceId: Long, limit: Int, clear: Boolean): String =
        """
        var dt = window.__etaDevtools;
        var level = ${JSONObject.quote(level)};
        var since = $sinceId;
        var limit = $limit;
        var clearFirst = $clear;
        var list = dt && dt.console ? dt.console.slice() : [];
        var filtered = list.filter(function (entry) {
          return (level === 'all' || entry.level === level) && entry.id > since;
        });
        var picked = filtered.slice(-limit);
        if (clearFirst && dt && dt.console) dt.console.length = 0;
        return {
          instrumented: !!(dt && dt.installed),
          entries: picked,
          returned: picked.length,
          total: filtered.length,
          more: filtered.length > picked.length,
          last: dt ? dt.nextConsole - 1 : 0,
          cleared: clearFirst
        };
        """.trimIndent()

    /** 读网络：fetch/XHR 元数据；`include_resources` 时附带 performance 里的图片、脚本、样式等资源。 */
    fun networkEntries(
        urlContains: String,
        method: String,
        onlyErrors: Boolean,
        sinceId: Long,
        limit: Int,
        includeResources: Boolean,
    ): String =
        """
        var dt = window.__etaDevtools;
        var needle = ${JSONObject.quote(urlContains)}.toLowerCase();
        var method = ${JSONObject.quote(method)}.toUpperCase();
        var onlyErrors = $onlyErrors;
        var since = $sinceId;
        var limit = $limit;
        var list = dt && dt.net ? dt.net.slice() : [];
        var filtered = list.filter(function (entry) {
          if (entry.id <= since) return false;
          if (needle && entry.url.toLowerCase().indexOf(needle) < 0) return false;
          if (method && entry.method !== method) return false;
          if (onlyErrors && !(entry.error || (entry.status !== null && entry.status >= 400))) return false;
          return true;
        });
        var picked = filtered.slice(-limit).map(function (entry) {
          var body = dt.bodies[entry.id];
          return {
            id: entry.id, kind: entry.kind, method: entry.method, url: entry.url,
            start: entry.start, status: entry.status, ok: entry.ok, duration: entry.duration,
            bytes: entry.bytes, type: entry.type, error: entry.error,
            body: !!body, truncated: !!(body && body.truncated),
            body_skipped: entry.body_skipped || ''
          };
        });
        var resources = [];
        if ($includeResources) {
          try {
            var perf = performance.getEntriesByType('resource');
            for (var index = perf.length - 1; index >= 0 && resources.length < 50; index--) {
              var item = perf[index];
              if (!/^https?:/i.test(item.name)) continue;
              if (item.initiatorType === 'fetch' || item.initiatorType === 'xmlhttprequest') continue;
              resources.push({
                kind: 'resource',
                initiator: item.initiatorType || '',
                url: String(item.name).slice(0, 500),
                start: Math.round(item.startTime),
                duration: Math.round(item.duration),
                bytes: item.transferSize || 0,
                status: item.responseStatus || null
              });
            }
            resources.reverse();
          } catch (ignored) {}
        }
        return {
          instrumented: !!(dt && dt.installed),
          entries: picked,
          returned: picked.length,
          total: filtered.length,
          more: filtered.length > picked.length,
          last: dt ? dt.nextNet - 1 : 0,
          resources: resources
        };
        """.trimIndent()

    /**
     * 媒体候选清单：网络记录、资源时序、video/audio/source 与 Blob 四个来源合并。
     *
     * 返回给模型的 `url` 已经脱敏；真正的地址只留在页面内的 `mediaById` 里，
     * `download` 用 id 取用，签名参数不会进入模型上下文。HLS 与 DASH 标成可合并下载，
     * 单个分片只标出、不当作可下载文件。
     */
    fun mediaEntries(limit: Int): String =
        """
        var limit = $limit;
        var dt = window.__etaDevtools;
        if (!dt || !dt.installed) {
          return { instrumented: false, entries: [], returned: 0, total: 0, more: false };
        }
        var rememberMedia = dt.rememberMedia || function () { return null; };
        var limitText = dt.limitText || function (value, max) {
          var text = String(value == null ? '' : value);
          return text.length > max ? text.slice(0, max) : text;
        };
        var redactUrl = dt.redactUrl || function (value) { return String(value == null ? '' : value); };
        try {
          var list = dt.net || [];
          for (var index = Math.max(0, list.length - 80); index < list.length; index++) {
            var entry = list[index];
            var actual = entry.actual || entry.url;
            rememberMedia(actual, entry.type, 'network', { size: entry.bytes });
          }
        } catch (ignored) {}
        try {
          var perf = performance.getEntriesByType('resource');
          for (var index = perf.length - 1; index >= 0 && index >= perf.length - 200; index--) {
            var item = perf[index];
            rememberMedia(item.name, '', 'resource', { size: item.transferSize || 0 });
          }
        } catch (ignored) {}
        try {
          var nodes = document.querySelectorAll('video,audio,source');
          for (var index = 0; index < nodes.length && index < 60; index++) {
            var node = nodes[index];
            var tag = String(node.tagName || '').toLowerCase();
            var type = String(node.type || node.getAttribute('type') || '');
            if (!type && tag === 'video') type = 'video/mp4';
            if (!type && tag === 'audio') type = 'audio/mpeg';
            var candidates = [node.currentSrc, node.src, node.getAttribute('src')];
            for (var candidateIndex = 0; candidateIndex < candidates.length; candidateIndex++) {
              var value = candidates[candidateIndex];
              if (value) rememberMedia(value, type, 'dom', { title: node.title || '' });
            }
            if (node.querySelectorAll) {
              var children = node.querySelectorAll('source');
              for (var childIndex = 0; childIndex < children.length; childIndex++) {
                var child = children[childIndex];
                rememberMedia(child.src || child.getAttribute('src'), child.type || '', 'dom', {});
              }
            }
          }
        } catch (ignored) {}
        try {
          Object.keys(dt.blobs || {}).forEach(function (url) {
            var blob = dt.blobs[url];
            rememberMedia(url, blob.type, 'blob', { size: blob.size, blob: true });
          });
        } catch (ignored) {}
        var ids = Object.keys(dt.mediaById || {}).map(Number).sort(function (left, right) {
          return right - left;
        });
        var entries = [];
        for (var index = 0; index < ids.length && entries.length < limit; index++) {
          var item = dt.mediaById[ids[index]];
          if (!item) continue;
          var kind = item.kind || '';
          var segmented = kind === 'hls' || kind === 'dash' || kind === 'segment';
          var note = '';
          if (kind === 'hls') note = 'HLS 播放列表；download 会按顺序合并分片（直播流与 SAMPLE-AES 加密不支持）';
          else if (kind === 'dash') note = 'DASH 清单；download 会按清单合并分片（DRM 加密的流无法下载）';
          else if (kind === 'segment') note = '媒体分片；单独下载不能直接播放';
          entries.push({
            id: item.id,
            kind: kind,
            type: item.type || '',
            url: limitText(redactUrl(item.url), 500),
            size: item.size == null ? null : item.size,
            name: item.name || '',
            sources: item.sources.slice(),
            blob: !!item.blob,
            segmented: segmented,
            downloadable: kind === 'hls' || kind === 'dash' || !segmented,
            note: note
          });
        }
        return {
          instrumented: true,
          entries: entries,
          returned: entries.length,
          total: ids.length,
          more: ids.length > entries.length
        };
        """.trimIndent()

    /** 只供宿主使用：按媒体 id 取回真实地址，结果不进工具回包。 */
    fun mediaResolve(id: Long): String =
        """
        var dt = window.__etaDevtools;
        var item = dt && dt.mediaById ? dt.mediaById[$id] : null;
        if (!item) {
          return { ok: false, code: 'MEDIA_NOT_FOUND', error: '这个媒体 id 已失效；先重新 media' };
        }
        return {
          ok: true,
          id: item.id,
          url: item.url,
          type: item.type || '',
          kind: item.kind || '',
          name: item.name || '',
          size: item.size == null ? null : item.size,
          blob: !!item.blob,
          segmented: !!item.segmented
        };
        """.trimIndent()

    /**
     * Blob 下载：页面把 Blob 切成 base64 分片交给宿主桥。
     *
     * `target` 可以是 media 列表里的 id，也可以是页面刚点下来的 `blob:` 地址。
     * 真正的文件名、目录与大小上限都在宿主侧决定；脚本只负责读 Blob。
     */
    fun blobExportStart(
        exportToken: String,
        bridgeToken: String,
        target: String,
        fileName: String,
        mimeType: String,
        chunkBytes: Int,
    ): String =
        """
        var exportToken = ${JSONObject.quote(exportToken)};
        var bridgeToken = ${JSONObject.quote(bridgeToken)};
        var target = ${JSONObject.quote(target)};
        var fileName = ${JSONObject.quote(fileName)};
        var mimeType = ${JSONObject.quote(mimeType)};
        var chunkBytes = $chunkBytes;
        var dt = window.__etaDevtools;
        var box = { done: false, ok: false, value: null, error: '', started: Date.now() };
        if (!dt || !dt.blobExports) {
          return { started: false, error: '页面没有调试钩子；先打开页面再下载' };
        }
        dt.blobExports[exportToken] = box;
        try {
          var keys = Object.keys(dt.blobExports);
          while (keys.length > 20) delete dt.blobExports[keys.shift()];
        } catch (ignored) {}
        function finishBlob(ok, value, error) {
          box.done = true;
          box.ok = ok;
          if (ok) box.value = value;
          else box.error = String(error || 'Blob 下载失败').slice(0, 600);
        }
        function arrayBufferToBase64(buffer) {
          var bytes = new Uint8Array(buffer);
          var binary = '';
          var step = 0x8000;
          for (var offset = 0; offset < bytes.length; offset += step) {
            binary += String.fromCharCode.apply(null, bytes.subarray(offset, offset + step));
          }
          return btoa(binary);
        }
        (async function () {
          var transfer = '';
          var sink = window.__etaBlobSink;
          try {
            if (!sink) throw new Error('Blob 下载桥没有安装');
            var item = dt.mediaById[target] || dt.blobs[target] || null;
            if (!item) {
              item = { url: target, type: '', name: '', size: null };
            }
            var blob = null;
            if (item.url && item.url.indexOf('blob:') === 0) {
              var meta = dt.blobs[item.url];
              if (meta && meta.blob) blob = meta.blob;
              else blob = await (await fetch(item.url)).blob();
            } else if (item.url) {
              blob = await (await fetch(item.url)).blob();
            } else {
              throw new Error('这个媒体没有可读取的 Blob');
            }
            var mime = mimeType || blob.type || item.type || 'application/octet-stream';
            var name = fileName || item.name || '';
            var begin = JSON.parse(String(sink.begin(bridgeToken, blob.size, mime, name)));
            if (!begin.ok) throw new Error(begin.error || '无法开始 Blob 下载');
            transfer = begin.transfer;
            var step = Math.max(32768, Math.min(Number(chunkBytes) || 131072, 1048576));
            for (var offset = 0; offset < blob.size; offset += step) {
              var slice = blob.slice(offset, Math.min(offset + step, blob.size));
              var buffer = await slice.arrayBuffer();
              var encoded = arrayBufferToBase64(buffer);
              var appended = JSON.parse(String(sink.append(bridgeToken, transfer, encoded)));
              if (!appended.ok) throw new Error(appended.error || 'Blob 分片写入失败');
            }
            var end = JSON.parse(String(sink.finish(bridgeToken, transfer)));
            if (!end.ok) throw new Error(end.error || 'Blob 下载没有保存成功');
            finishBlob(true, end, '');
          } catch (error) {
            if (transfer) {
              try { sink.abort(bridgeToken, transfer, '已中止'); } catch (ignored) {}
            }
            finishBlob(false, null, error && error.message ? error.message : error);
          }
        })();
        return { started: true };
        """.trimIndent()

    fun blobExportPoll(token: String): String =
        """
        var box = window.__etaDevtools && window.__etaDevtools.blobExports
          ? window.__etaDevtools.blobExports[${JSONObject.quote(token)}] : null;
        if (!box) {
          return { done: false, ok: false, error: 'EXPORT_NOT_FOUND' };
        }
        return {
          done: !!box.done,
          ok: !!box.ok,
          value: box.value || null,
          error: box.error || ''
        };
        """.trimIndent()

    /** 取某条请求留存的文本正文。 */
    fun networkBody(id: Long): String =
        """
        var dt = window.__etaDevtools;
        var id = $id;
        var body = dt && dt.bodies ? dt.bodies[id] : null;
        if (!body) {
          return {
            available: false, id: id,
            reason: dt ? '没有这份正文：响应不是文本、为二进制或媒体、超过 1 MB、被页面读取过，或已被更晚的正文挤出保留区' :
              '页面没有调试钩子；钩子只从本页下一次加载起生效'
          };
        }
        return {
          available: true, id: id, body: body.text, type: body.type,
          bytes: body.bytes, truncated: !!body.truncated
        };
        """.trimIndent()

    /** 结构化查询：不看截图，直接把匹配元素的标签、文本、属性与位置交给模型。 */
    fun query(selector: String, limit: Int): String =
        """
        var selector = ${JSONObject.quote(selector)};
        var limit = $limit;
        var devtools = window.__etaDevtools;
        var redact = devtools && devtools.redactText ? devtools.redactText : function (value) {
          return String(value == null ? '' : value);
        };
        var sensitive = devtools && devtools.isSensitiveInput ? devtools.isSensitiveInput : function () { return false; };
        var nodes = document.querySelectorAll(selector);
        var entries = [];
        for (var index = 0; index < nodes.length && entries.length < limit; index++) {
          var node = nodes[index];
          var rect = node.getBoundingClientRect();
          var style = null;
          try { style = getComputedStyle(node); } catch (ignored) {}
          var attrs = {};
          if (node.attributes) {
            for (var attrIndex = 0; attrIndex < node.attributes.length && attrIndex < 20; attrIndex++) {
              var attr = node.attributes[attrIndex];
              if (/^on/i.test(attr.name)) continue;
              var attrValue = sensitive(node) && attr.name === 'value' ? '[REDACTED]' : redact(attr.value);
              attrs[attr.name] = String(attrValue).slice(0, 200);
            }
          }
          var value = null;
          if (node.tagName && /^(INPUT|TEXTAREA|SELECT)$/.test(node.tagName) && !sensitive(node)) {
            try { value = redact(String(node.value == null ? '' : node.value)).slice(0, 200); } catch (ignored) {}
          }
          entries.push({
            tag: String(node.tagName || '').toLowerCase(),
            text: redact(String(node.textContent || '')).replace(/\s+/g, ' ').trim().slice(0, 200),
            value: value,
            attrs: attrs,
            x: Math.round(rect.left), y: Math.round(rect.top),
            width: Math.round(rect.width), height: Math.round(rect.height),
            visible: !!style && style.visibility !== 'hidden' && style.display !== 'none' &&
              Number(style.opacity || 1) > 0 && rect.width > 0 && rect.height > 0,
            enabled: !node.disabled,
            sensitive: sensitive(node)
          });
        }
        return {
          selector: selector,
          entries: entries,
          returned: entries.length,
          total: nodes.length,
          more: nodes.length > entries.length
        };
        """.trimIndent()

    /**
     * DOM 级操作：不走真实触摸，直接调用元素自己的 click/value/submit。
     * 回执里的 synthetic=true 表示页面若只认真实指针事件，仍需改用 browser_use。
     */
    fun act(selector: String, operation: String, text: String, submit: Boolean): String =
        """
        var selector = ${JSONObject.quote(selector)};
        var operation = ${JSONObject.quote(operation)};
        var text = ${JSONObject.quote(text)};
        var submit = $submit;
        var devtools = window.__etaDevtools;
        var redact = devtools && devtools.redactText ? devtools.redactText : function (value) {
          return String(value == null ? '' : value);
        };
        var sensitive = devtools && devtools.isSensitiveInput ? devtools.isSensitiveInput : function () { return false; };
        var node = document.querySelector(selector);
        if (!node) throw new Error('TARGET_NOT_FOUND: ' + selector);
        var tag = String(node.tagName || '').toLowerCase();
        var matched = document.querySelectorAll(selector).length;
        if (operation === 'click' || operation === 'submit') {
          if (node.disabled) throw new Error('TARGET_DISABLED');
          if (operation === 'click') {
            try { node.scrollIntoView({ block: 'center', inline: 'center' }); } catch (ignored) {}
            try { node.focus(); } catch (ignored) {}
            node.click();
          } else {
            var form = node.tagName === 'FORM' ? node : (node.closest ? node.closest('form') : null);
            if (!form) throw new Error('TARGET_NOT_FOUND: form');
            if (form.requestSubmit) form.requestSubmit(); else form.submit();
          }
        } else if (operation === 'focus') {
          try { node.scrollIntoView({ block: 'center', inline: 'center' }); } catch (ignored) {}
          node.focus();
        } else if (operation === 'type') {
          if (sensitive(node)) throw new Error('FORBIDDEN: 密码、验证码与凭据字段只能由用户本人填写');
          var editable = tag === 'input' || tag === 'textarea' ||
            (node.isContentEditable && node.getAttribute && node.getAttribute('contenteditable') !== 'false');
          if (!editable) throw new Error('TARGET_NOT_EDITABLE');
          try { node.scrollIntoView({ block: 'center', inline: 'center' }); } catch (ignored) {}
          node.focus();
          if (node.isContentEditable) {
            node.textContent = text;
          } else {
            var prototype = tag === 'textarea' ? window.HTMLTextAreaElement.prototype : window.HTMLInputElement.prototype;
            var descriptor = Object.getOwnPropertyDescriptor(prototype, 'value');
            if (descriptor && descriptor.set) descriptor.set.call(node, text); else node.value = text;
          }
          try { node.dispatchEvent(new InputEvent('input', { bubbles: true, inputType: 'insertText', data: null })); } catch (ignored) {}
          try { node.dispatchEvent(new Event('change', { bubbles: true })); } catch (ignored) {}
          if (submit) {
            var ownerForm = node.closest ? node.closest('form') : null;
            if (ownerForm) {
              if (ownerForm.requestSubmit) ownerForm.requestSubmit(); else ownerForm.submit();
            }
          }
        } else if (operation === 'select') {
          if (tag !== 'select') throw new Error('TARGET_NOT_EDITABLE');
          var option = null;
          for (var index = 0; index < node.options.length; index++) {
            var candidate = node.options[index];
            if (String(candidate.value) === text || String(candidate.textContent || '').trim() === text) {
              option = candidate;
              break;
            }
          }
          if (!option) throw new Error('OPTION_NOT_FOUND');
          node.value = option.value;
          try { node.dispatchEvent(new Event('input', { bubbles: true })); } catch (ignored) {}
          try { node.dispatchEvent(new Event('change', { bubbles: true })); } catch (ignored) {}
        } else {
          throw new Error('INVALID_ARGUMENT: operation');
        }
        var currentValue = null;
        if (node.tagName && /^(INPUT|TEXTAREA|SELECT)$/.test(node.tagName) && !sensitive(node)) {
          try { currentValue = redact(String(node.value == null ? '' : node.value)).slice(0, 200); } catch (ignored) {}
        }
        return {
          operation: operation,
          selector: selector,
          tag: tag,
          matched: matched,
          value: currentValue,
          url: location.href,
          title: document.title,
          synthetic: true
        };
        """.trimIndent()

    /**
     * 真实触摸兜底：只取元素中心的视口坐标与像素比，由宿主注入可信触摸。
     * 脚本层 click 会被部分站点判为非人工操作，这时改走这里。
     */
    fun touchPoint(selector: String): String =
        """
        var selector = ${JSONObject.quote(selector)};
        var devtools = window.__etaDevtools;
        var redact = devtools && devtools.redactText ? devtools.redactText : function (value) {
          return String(value == null ? '' : value);
        };
        var sensitive = devtools && devtools.isSensitiveInput ? devtools.isSensitiveInput : function () { return false; };
        var node = document.querySelector(selector);
        if (!node) throw new Error('TARGET_NOT_FOUND: ' + selector);
        if (node.disabled) throw new Error('TARGET_DISABLED');
        try { node.scrollIntoView({ block: 'center', inline: 'center', behavior: 'instant' }); } catch (ignored) {}
        var rect = node.getBoundingClientRect();
        if (!(rect.width > 0 && rect.height > 0)) throw new Error('TARGET_NOT_VISIBLE: 元素没有可见尺寸');
        var cssX = rect.left + rect.width / 2;
        var cssY = rect.top + rect.height / 2;
        var width = window.innerWidth || 0;
        var height = window.innerHeight || 0;
        if (cssX < 0 || cssY < 0 || cssX > width || cssY > height) {
          throw new Error('OUT_OF_VIEWPORT: 元素中心不在视口内；滚动页面后再调用');
        }
        var preview = '';
        if (!sensitive(node)) {
          try { preview = redact(String(node.innerText || node.value || '')).replace(/\s+/g, ' ').trim().slice(0, 80); } catch (ignored) {}
        }
        return {
          selector: selector,
          tag: String(node.tagName || '').toLowerCase(),
          text: preview,
          matched: document.querySelectorAll(selector).length,
          css_x: cssX,
          css_y: cssY,
          viewport_width: width,
          viewport_height: height,
          device_pixel_ratio: window.devicePixelRatio || 1,
          trusted_touch: true
        };
        """.trimIndent()

    /**
     * 页面上下文请求：与 fetch 同源同权限，响应正文按凭据字段脱敏。
     * 跨域默认不带凭据；要带凭据只能留在同源，避免把登录态送出去。
     */
    fun requestStart(
        method: String,
        url: String,
        body: String,
        contentType: String,
        credentials: String,
        token: String,
    ): String =
        """
        var method = ${JSONObject.quote(method)};
        var url = ${JSONObject.quote(url)};
        var body = ${JSONObject.quote(body)};
        var contentType = ${JSONObject.quote(contentType)};
        var credentials = ${JSONObject.quote(credentials)};
        var token = ${JSONObject.quote(token)};
        var box = {
          token: token, done: false, ok: false, status: null,
          type: '', body: null, truncated: false, error: ''
        };
        window.__etaDevtoolsRequestBox = box;
        var devtools = window.__etaDevtools;
        var redact = devtools && devtools.redactText ? devtools.redactText : function (value) {
          return String(value == null ? '' : value);
        };
        function finish(ok, value) {
          box.done = true;
          box.ok = ok;
          if (!ok) {
            box.error = String(value && value.message ? value.message : value).slice(0, 600);
          }
        }
        try {
          var parsed = new URL(url, location.href);
          if (!/^https?:$/i.test(parsed.protocol)) {
            throw new Error('FORBIDDEN: 页面请求只支持 http 与 https');
          }
          var sameOrigin = parsed.origin === location.origin;
          if (!sameOrigin && credentials !== 'omit') {
            throw new Error('FORBIDDEN: 跨域请求不能携带页面登录态；跨域只允许 credentials=omit');
          }
          var headers = {};
          if (contentType) headers['Content-Type'] = contentType;
          var target = parsed.href;
          var init = {
            method: method,
            credentials: credentials,
            redirect: 'follow',
            headers: headers
          };
          if (body && method !== 'GET' && method !== 'HEAD') init.body = body;
          fetch(target, init).then(function (response) {
            box.status = response.status;
            box.ok = response.ok;
            try { box.type = String(response.headers.get('content-type') || '').split(';')[0].slice(0, 80); } catch (ignored) {}
            if (method === 'HEAD') {
              box.body = '';
              box.done = true;
              box.ok = response.ok;
              return;
            }
            response.text().then(function (text) {
              var redacted = redact(text);
              box.truncated = redacted.length > 8192;
              box.body = redacted.slice(0, 8192);
              box.done = true;
              box.ok = response.ok;
            }, function (error) {
              finish(false, error);
            });
          }, function (error) {
            finish(false, error);
          });
        } catch (error) {
          finish(false, error);
        }
        return {
          token: token, done: box.done, ok: box.ok, status: box.status,
          type: box.type, body: box.body, truncated: box.truncated, error: box.error
        };
        """.trimIndent()

    fun requestPoll(token: String): String =
        """
        var token = ${JSONObject.quote(token)};
        var box = window.__etaDevtoolsRequestBox;
        if (!box || box.token !== token) {
          return { done: true, ok: false, error: '结果已失效：页面执行了别的请求或已跳转' };
        }
        return {
          done: !!box.done, ok: !!box.ok, status: box.status,
          type: box.type, body: box.body, truncated: !!box.truncated, error: box.error || ''
        };
        """.trimIndent()

    /** 读一段 DOM 的 outerHTML；默认整页根节点。 */
    fun dom(selector: String?, maxChars: Int): String =
        """
        var selector = ${selector?.let(JSONObject::quote) ?: "null"};
        var max = $maxChars;
        var target = selector ? document.querySelector(selector) : document.documentElement;
        if (!target) throw new Error('TARGET_NOT_FOUND: ' + selector);
        var clone = target.cloneNode(true);
        var redacted = 0;
        try {
          var fields = clone.querySelectorAll ? clone.querySelectorAll('input, textarea') : [];
          for (var index = 0; index < fields.length; index++) {
            var field = fields[index];
            var sensitive = field.tagName.toLowerCase() === 'input' &&
              (String(field.type || '').toLowerCase() === 'password' ||
               String(field.type || '').toLowerCase() === 'hidden' ||
               /(pass(word|wd)?|pwd|token|secret|one[-_]?time[-_]?code|otp)/i.test(
                 String(field.getAttribute('autocomplete') || '') + ' ' +
                 String(field.getAttribute('name') || '') + ' ' + String(field.id || '')
               ));
            if (sensitive) {
              if (field.hasAttribute('value')) field.removeAttribute('value');
              if (field.tagName.toLowerCase() === 'textarea') field.textContent = '';
              redacted++;
            }
          }
        } catch (ignored) {}
        var html = String(clone.outerHTML || '');
        var redact = window.__etaDevtools && window.__etaDevtools.redactText;
        if (redact) html = redact(html);
        var matched = 1;
        if (selector) {
          try { matched = document.querySelectorAll(selector).length; } catch (ignored) { matched = 1; }
        }
        return {
          selector: selector || ':root',
          tag: String(target.tagName || '').toLowerCase(),
          html: html.slice(0, max),
          length: html.length,
          matched: matched,
          redacted: redacted,
          truncated: html.length > max
        };
        """.trimIndent()

    /**
     * 在页面里执行一段 JavaScript，结果按 JSON 安全的形状交回。
     *
     * 异步结果先放进 `__etaDevtoolsEvalBox`，由 Kotlin 侧轮询；同步结果当场就带 done。
     * 序列化有深度、条数、字符串长度三重上限，循环引用不会卡住页面。
     */
    fun evalStart(expression: String, awaitPromise: Boolean, token: String): String =
        """
        var token = ${JSONObject.quote(token)};
        var expression = ${JSONObject.quote(expression)};
        var awaitPromise = $awaitPromise;
        var box = {
          token: token, done: false, ok: false, value: null,
          type: 'undefined', error: '', truncated: false
        };
        window.__etaDevtoolsEvalBox = box;
        var devtools = window.__etaDevtools;
        var redact = devtools && devtools.redactText ? devtools.redactText : function (value) {
          return String(value == null ? '' : value);
        };
        var secretKey = /(pass(word|wd)?|pwd|token|secret|api[-_]?key|authorization|cookie|session(id)?|credential|one[-_]?time[-_]?code|otp)/i;
        var guardTimer = setTimeout(function () {
          window.__etaDevtoolsGuard = false;
        }, 6000);
        window.__etaDevtoolsGuard = true;

        function describe(value, depth, seen) {
          try {
            if (value === undefined) return { value: null, type: 'undefined' };
            if (value === null) return { value: null, type: 'null' };
            var kind = typeof value;
            if (kind === 'string') return { value: redact(value).slice(0, 2000), type: 'string' };
            if (kind === 'number' || kind === 'boolean') return { value: value, type: kind };
            if (kind === 'bigint') return { value: String(value), type: 'bigint' };
            if (kind === 'symbol') return { value: String(value), type: 'symbol' };
            if (kind === 'function') return { value: 'function ' + (value.name || 'anonymous'), type: 'function' };
            if (value instanceof Error) {
              return {
                value: {
                  name: value.name,
                  message: redact(String(value.message || '')).slice(0, 600),
                  stack: redact(String(value.stack || '')).slice(0, 800)
                },
                type: 'error'
              };
            }
            if (typeof Node !== 'undefined' && value instanceof Node) {
              if (value.nodeType === 1) {
                var text = redact(String(value.textContent || '')).replace(/\s+/g, ' ').trim().slice(0, 200);
                return {
                  value: '<' + String(value.tagName || '').toLowerCase() +
                    (value.id ? ' id="' + value.id + '"' : '') + '> ' + text,
                  type: 'element'
                };
              }
              return { value: String(value.nodeName), type: 'node' };
            }
            if (value instanceof Date) return { value: value.toISOString(), type: 'date' };
            if (value instanceof RegExp) return { value: String(value), type: 'regexp' };
            if (typeof Promise !== 'undefined' && value instanceof Promise) {
              return { value: '[Promise]', type: 'promise' };
            }
            if (seen.indexOf(value) >= 0) return { value: '[循环引用]', type: 'circular' };
            if (depth >= 3) {
              return {
                value: Array.isArray(value) ? '[数组 ' + value.length + ']' : '[对象]',
                type: 'object'
              };
            }
            seen.push(value);
            var out;
            var truncated = false;
            var sequence = null;
            if (Array.isArray(value)) {
              sequence = value;
            } else if (typeof Map !== 'undefined' && value instanceof Map) {
              sequence = Array.from(value.entries()).map(function (pair) { return [pair[0], pair[1]]; });
            } else if (typeof Set !== 'undefined' && value instanceof Set) {
              sequence = Array.from(value.values());
            }
            if (sequence) {
              out = [];
              for (var index = 0; index < sequence.length && index < 50; index++) {
                var item = describe(sequence[index], depth + 1, seen);
                out.push(item.value);
                if (item.truncated) truncated = true;
              }
              if (sequence.length > 50) {
                truncated = true;
                out.push('…还有 ' + (sequence.length - 50) + ' 项');
              }
            } else {
              out = {};
              var keys = Object.keys(value);
              for (var keyIndex = 0; keyIndex < keys.length && keyIndex < 50; keyIndex++) {
                var key = keys[keyIndex];
                if (secretKey.test(key)) {
                  out[key] = '[REDACTED]';
                  continue;
                }
                var child = describe(value[key], depth + 1, seen);
                out[key] = child.value;
                if (child.truncated) truncated = true;
              }
              if (keys.length > 50) {
                truncated = true;
                out['…'] = '还有 ' + (keys.length - 50) + ' 个键';
              }
            }
            seen.pop();
            return { value: out, type: kind, truncated: truncated };
          } catch (error) {
            return { value: redact(String(error && error.message ? error.message : error)).slice(0, 200), type: 'error' };
          }
        }

        function finish(ok, value) {
          window.__etaDevtoolsGuard = false;
          clearTimeout(guardTimer);
          box.done = true;
          box.ok = ok;
          if (!ok) {
            box.error = String(value && value.message ? value.message : value).slice(0, 600);
            return;
          }
          var described = describe(value, 0, []);
          box.value = described.value;
          box.type = described.type;
          box.truncated = !!described.truncated;
        }

        try {
          var result = (0, eval)(expression);
          if (awaitPromise) {
            Promise.resolve(result).then(function (value) {
              finish(true, value);
            }, function (error) {
              finish(false, error);
            });
          } else {
            finish(true, result);
          }
        } catch (error) {
          finish(false, error);
        }
        return {
          token: token, done: box.done, ok: box.ok, value: box.value,
          type: box.type, error: box.error, truncated: box.truncated
        };
        """.trimIndent()

    fun evalPoll(token: String): String =
        """
        var token = ${JSONObject.quote(token)};
        var box = window.__etaDevtoolsEvalBox;
        if (!box || box.token !== token) {
          window.__etaDevtoolsGuard = false;
          return { done: true, ok: false, error: '结果已失效：页面执行了别的脚本或已跳转', type: 'error' };
        }
        if (box.done) window.__etaDevtoolsGuard = false;
        return {
          done: !!box.done, ok: !!box.ok, value: box.value,
          type: box.type, error: box.error || '', truncated: !!box.truncated
        };
        """.trimIndent()
}
