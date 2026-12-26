package io.github.mangi.eta.plugin

import org.json.JSONObject

/**
 * V8 隔离运行时内置的 Node 兼容层：CommonJS/ESM 壳、常用同步内置模块、虚拟模块解析、定时器与异步 Promise 泵。
 * 只补齐纯 JS 工具库与包内模块的高频依赖；网络仅通过已授权宿主 broker 提供，不直接访问文件或启动进程。
 */
internal object V8NodeCompat {
    const val VERSION = "0.5.0"

    val PRELUDE: String = """(function (root) {
  if (!root) return;
  root.global = root;
  if (typeof root.globalThis === "undefined") root.globalThis = root;

  function unsupported(name, hint) {
    var error = new Error("ERR_NODE_BUILTIN_UNSUPPORTED: " + name + (hint ? " (" + hint + ")" : ""));
    error.code = "ERR_NODE_BUILTIN_UNSUPPORTED";
    return error;
  }

  function base64Encode(bytes, start, end) {
    var alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    var out = "";
    var i = start;
    for (; i + 2 < end; i += 3) {
      var n = (bytes[i] << 16) | (bytes[i + 1] << 8) | bytes[i + 2];
      out += alphabet.charAt((n >> 18) & 63) + alphabet.charAt((n >> 12) & 63) +
        alphabet.charAt((n >> 6) & 63) + alphabet.charAt(n & 63);
    }
    if (i < end) {
      var a = bytes[i];
      var b = i + 1 < end ? bytes[i + 1] : 0;
      var m = (a << 16) | (b << 8);
      out += alphabet.charAt((m >> 18) & 63) + alphabet.charAt((m >> 12) & 63);
      out += i + 1 < end ? alphabet.charAt((m >> 6) & 63) + "=" : "==";
    }
    return out;
  }

  var base64Lookup = null;
  function base64Decode(text) {
    if (base64Lookup === null) {
      base64Lookup = {};
      var chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
      for (var i = 0; i < chars.length; i++) base64Lookup[chars.charAt(i)] = i;
    }
    var clean = String(text).replace(/[^A-Za-z0-9+/=]/g, "");
    var out = [];
    for (var p = 0; p < clean.length; p += 4) {
      var c0 = base64Lookup[clean.charAt(p)] || 0;
      var c1 = base64Lookup[clean.charAt(p + 1)] || 0;
      var c2 = clean.charAt(p + 2) === "=" ? -1 : (base64Lookup[clean.charAt(p + 2)] || 0);
      var c3 = clean.charAt(p + 3) === "=" ? -1 : (base64Lookup[clean.charAt(p + 3)] || 0);
      out.push((c0 << 2) | (c1 >> 4));
      if (c2 >= 0) out.push(((c1 & 15) << 4) | (c2 >> 2));
      if (c2 >= 0 && c3 >= 0) out.push(((c2 & 3) << 6) | c3);
    }
    return out;
  }

  function utf8Encode(text) {
    var str = String(text);
    var bytes = [];
    for (var i = 0; i < str.length; i++) {
      var code = str.charCodeAt(i);
      if (code >= 0xd800 && code <= 0xdbff && i + 1 < str.length) {
        var next = str.charCodeAt(i + 1);
        if (next >= 0xdc00 && next <= 0xdfff) {
          code = ((code - 0xd800) << 10) + (next - 0xdc00) + 0x10000;
          i++;
        }
      }
      if (code < 0x80) {
        bytes.push(code);
      } else if (code < 0x800) {
        bytes.push(0xc0 | (code >> 6), 0x80 | (code & 63));
      } else if (code < 0x10000) {
        bytes.push(0xe0 | (code >> 12), 0x80 | ((code >> 6) & 63), 0x80 | (code & 63));
      } else {
        bytes.push(0xf0 | (code >> 18), 0x80 | ((code >> 12) & 63), 0x80 | ((code >> 6) & 63), 0x80 | (code & 63));
      }
    }
    return bytes;
  }

  function utf8Decode(bytes) {
    var out = "";
    var i = 0;
    while (i < bytes.length) {
      var b0 = bytes[i++];
      if (b0 < 0x80) {
        out += String.fromCharCode(b0);
      } else if ((b0 & 0xe0) === 0xc0) {
        var b1 = i < bytes.length ? bytes[i++] : 0;
        var c1 = ((b0 & 31) << 6) | (b1 & 63);
        out += (b1 & 0xc0) === 0x80 && c1 >= 0x80 ? String.fromCharCode(c1) : "\ufffd";
      } else if ((b0 & 0xf0) === 0xe0) {
        var c2b1 = i < bytes.length ? bytes[i++] : 0;
        var c2b2 = i < bytes.length ? bytes[i++] : 0;
        var c2 = ((b0 & 15) << 12) | ((c2b1 & 63) << 6) | (c2b2 & 63);
        out += (c2b1 & 0xc0) === 0x80 && (c2b2 & 0xc0) === 0x80 && c2 >= 0x800 ? String.fromCharCode(c2) : "\ufffd";
      } else if ((b0 & 0xf8) === 0xf0) {
        var c3b1 = i < bytes.length ? bytes[i++] : 0;
        var c3b2 = i < bytes.length ? bytes[i++] : 0;
        var c3b3 = i < bytes.length ? bytes[i++] : 0;
        var c3 = ((b0 & 7) << 18) | ((c3b1 & 63) << 12) | ((c3b2 & 63) << 6) | (c3b3 & 63);
        if ((c3b1 & 0xc0) === 0x80 && (c3b2 & 0xc0) === 0x80 && (c3b3 & 0xc0) === 0x80 && c3 >= 0x10000) {
          c3 -= 0x10000;
          out += String.fromCharCode(0xd800 + (c3 >> 10), 0xdc00 + (c3 & 1023));
        } else {
          out += "\ufffd";
        }
      } else {
        out += "\ufffd";
      }
    }
    return out;
  }

  function normalizeEncoding(encoding) {
    var enc = String(encoding || "utf8").toLowerCase().replace(/_/g, "-");
    if (enc === "utf-8" || enc === "utf8") return "utf8";
    if (enc === "latin1" || enc === "binary") return "latin1";
    if (enc === "ascii") return "ascii";
    if (enc === "base64" || enc === "base64url") return "base64";
    if (enc === "hex") return "hex";
    if (enc === "ucs2" || enc === "ucs-2" || enc === "utf16le" || enc === "utf-16le") return "utf16le";
    return "utf8";
  }

  function Buffer(arg) {
    return Buffer.from(arg);
  }
  Buffer.prototype = Object.create(Uint8Array.prototype);
  Buffer.prototype.constructor = Buffer;

  function wrapBytes(bytes) {
    var copy;
    if (bytes instanceof Uint8Array) {
      copy = bytes;
    } else {
      copy = new Uint8Array(bytes.length);
      for (var i = 0; i < bytes.length; i++) copy[i] = bytes[i] & 255;
    }
    Object.setPrototypeOf(copy, Buffer.prototype);
    copy._isBuffer = true;
    return copy;
  }

  function bytesFromArray(list) {
    var arr = new Uint8Array(list.length);
    for (var i = 0; i < list.length; i++) arr[i] = list[i] & 255;
    return wrapBytes(arr);
  }

  Buffer.isBuffer = function (value) {
    return !!value && value._isBuffer === true;
  };

  Buffer.from = function (value, encoding, offset, length) {
    if (typeof value === "string") {
      var enc = normalizeEncoding(encoding);
      if (enc === "base64") return bytesFromArray(base64Decode(value));
      if (enc === "hex") {
        var cleanHex = String(value).replace(/[^0-9a-fA-F]/g, "");
        var hexBytes = [];
        for (var h = 0; h + 1 < cleanHex.length; h += 2) hexBytes.push(parseInt(cleanHex.substr(h, 2), 16));
        return bytesFromArray(hexBytes);
      }
      if (enc === "latin1" || enc === "ascii") {
        var chars = [];
        for (var i = 0; i < value.length; i++) chars.push(enc === "ascii" ? value.charCodeAt(i) & 127 : value.charCodeAt(i) & 255);
        return bytesFromArray(chars);
      }
      if (enc === "utf16le") {
        var pairs = [];
        for (var j = 0; j < value.length; j++) {
          var code = value.charCodeAt(j);
          pairs.push(code & 255, (code >> 8) & 255);
        }
        return bytesFromArray(pairs);
      }
      return bytesFromArray(utf8Encode(value));
    }
    if (value && typeof value.byteLength === "number" && typeof value !== "number") {
      var source = new Uint8Array(value.buffer ? value.buffer : value, value.byteOffset || 0, value.byteLength);
      var copy = new Uint8Array(source.length);
      for (var k = 0; k < source.length; k++) copy[k] = source[k];
      return wrapBytes(copy);
    }
    if (value && typeof value.length === "number") {
      var listCopy = [];
      for (var p = 0; p < value.length; p++) listCopy.push(value[p] & 255);
      return bytesFromArray(listCopy);
    }
    if (value === undefined && typeof offset === "number") {
      return Buffer.alloc(offset);
    }
    return Buffer.alloc(0);
  };

  Buffer.alloc = function (size, fill, encoding) {
    var n = Number(size) || 0;
    if (n < 0 || n > 536870888) throw new RangeError("Invalid buffer size: " + n);
    var arr = new Uint8Array(n);
    if (fill !== undefined && fill !== 0 && fill !== null) {
      if (typeof fill === "number") {
        for (var i = 0; i < n; i++) arr[i] = fill & 255;
      } else {
        var pattern = Buffer.from(fill, encoding);
        for (var j = 0; j < n; j++) arr[j] = pattern[j % pattern.length];
      }
    }
    return wrapBytes(arr);
  };

  Buffer.allocUnsafe = function (size) { return Buffer.alloc(size); };
  Buffer.allocUnsafeSlow = Buffer.alloc;

  Buffer.byteLength = function (value, encoding) {
    if (Buffer.isBuffer(value) || value instanceof Uint8Array) return value.length;
    var enc = normalizeEncoding(encoding);
    if (enc === "base64") return Buffer.from(String(value), "base64").length;
    if (enc === "hex") return Math.floor(String(value).replace(/[^0-9a-fA-F]/g, "").length / 2);
    if (enc === "latin1" || enc === "ascii") return String(value).length;
    if (enc === "utf16le") return String(value).length * 2;
    return utf8Encode(String(value)).length;
  };

  Buffer.concat = function (list, totalLength) {
    if (!list || typeof list.length !== "number") throw new TypeError("list must be an Array of Buffers");
    var total = totalLength;
    if (total === undefined) {
      total = 0;
      for (var i = 0; i < list.length; i++) total += list[i].length;
    }
    var out = new Uint8Array(total);
    var offset = 0;
    for (var j = 0; j < list.length && offset < total; j++) {
      var item = list[j];
      var take = Math.min(item.length, total - offset);
      out.set(item.subarray ? item.subarray(0, take) : item, offset);
      offset += take;
    }
    return wrapBytes(out);
  };

  Buffer.compare = function (a, b) {
    var len = Math.min(a.length, b.length);
    for (var i = 0; i < len; i++) {
      if (a[i] !== b[i]) return a[i] < b[i] ? -1 : 1;
    }
    return a.length === b.length ? 0 : (a.length < b.length ? -1 : 1);
  };

  Buffer.isEncoding = function (encoding) {
    var enc = String(encoding || "").toLowerCase();
    return enc === "utf8" || enc === "utf-8" || enc === "hex" || enc === "base64" || enc === "base64url" ||
      enc === "ascii" || enc === "latin1" || enc === "binary" || enc === "ucs2" || enc === "utf16le";
  };

  Buffer.prototype.toString = function (encoding, start, end) {
    var enc = normalizeEncoding(encoding);
    var s = start === undefined ? 0 : Math.max(0, Number(start) || 0);
    var e = end === undefined ? this.length : Math.min(this.length, Number(end) || 0);
    if (s >= e) return "";
    var bytes = this.subarray ? this.subarray(s, e) : Array.prototype.slice.call(this, s, e);
    if (enc === "base64") return base64Encode(bytes, 0, bytes.length);
    if (enc === "hex") {
      var hex = "";
      for (var i = 0; i < bytes.length; i++) hex += (bytes[i] < 16 ? "0" : "") + bytes[i].toString(16);
      return hex;
    }
    if (enc === "latin1" || enc === "ascii") {
      var text = "";
      for (var j = 0; j < bytes.length; j++) text += String.fromCharCode(enc === "ascii" ? bytes[j] & 127 : bytes[j]);
      return text;
    }
    if (enc === "utf16le") {
      text = "";
      for (var k = 0; k + 1 < bytes.length; k += 2) text += String.fromCharCode(bytes[k] | (bytes[k + 1] << 8));
      return text;
    }
    return utf8Decode(bytes);
  };

  Buffer.prototype.toJSON = function () {
    return { type: "Buffer", data: Array.prototype.slice.call(this, 0) };
  };

  Buffer.prototype.equals = function (other) {
    if (!other || this.length !== other.length) return false;
    for (var i = 0; i < this.length; i++) if (this[i] !== other[i]) return false;
    return true;
  };

  Buffer.prototype.compare = function (other) { return Buffer.compare(this, other); };

  Buffer.prototype.slice = function (start, end) {
    var s = start === undefined ? 0 : Number(start);
    var e = end === undefined ? this.length : Number(end);
    if (s < 0) s = Math.max(this.length + s, 0);
    if (e < 0) e = Math.max(this.length + e, 0);
    return wrapBytes(this.subarray(Math.min(s, this.length), Math.min(e, this.length)));
  };
  Buffer.prototype.subarrayBuffer = Buffer.prototype.slice;

  Buffer.prototype.copy = function (target, targetStart, start, end) {
    var ts = targetStart === undefined ? 0 : Number(targetStart);
    var s = start === undefined ? 0 : Number(start);
    var e = end === undefined ? this.length : Number(end);
    var count = Math.min(Math.max(0, e - s), target.length - ts);
    for (var i = 0; i < count; i++) target[ts + i] = this[s + i];
    return count;
  };

  Buffer.prototype.write = function (value, offset, length, encoding) {
    var off = 0;
    var enc = "utf8";
    if (typeof offset === "string") {
      enc = offset;
    } else {
      off = Number(offset) || 0;
      if (typeof length === "string") {
        enc = length;
      } else if (typeof encoding === "string") {
        enc = encoding;
      }
    }
    var source = Buffer.from(String(value), enc);
    var max = typeof length === "number" ? Math.min(length, this.length - off) : Math.min(source.length, this.length - off);
    if (max <= 0) return 0;
    for (var i = 0; i < max; i++) this[off + i] = source[i];
    return max;
  };

  Buffer.prototype.fill = function (value, start, end, encoding) {
    var s = start === undefined ? 0 : Number(start);
    var e = end === undefined ? this.length : Number(end);
    var fillBytes = typeof value === "number" ? [value & 255] : Array.prototype.slice.call(Buffer.from(value, encoding));
    if (!fillBytes.length) return this;
    for (var i = s; i < e && i < this.length; i++) this[i] = fillBytes[(i - s) % fillBytes.length];
    return this;
  };

  Buffer.prototype.indexOf = function (value, byteOffset, encoding) {
    var needle = typeof value === "number" ? [value & 255] : Array.prototype.slice.call(Buffer.from(value, encoding));
    var from = byteOffset === undefined ? 0 : Number(byteOffset);
    if (from < 0) from = Math.max(0, this.length + from);
    if (!needle.length) return Math.min(from, this.length);
    for (var i = from; i <= this.length - needle.length; i++) {
      var hit = true;
      for (var j = 0; j < needle.length; j++) {
        if (this[i + j] !== needle[j]) { hit = false; break; }
      }
      if (hit) return i;
    }
    return -1;
  };

  Buffer.prototype.readUInt8 = function (offset) { return this[offset] || 0; };
  Buffer.prototype.readInt8 = function (offset) { var v = this[offset] || 0; return v > 127 ? v - 256 : v; };
  Buffer.prototype.writeUInt8 = function (value, offset) { this[offset] = value & 255; return offset + 1; };
  Buffer.prototype.readUInt16BE = function (offset) { return ((this[offset] || 0) << 8) | (this[offset + 1] || 0); };
  Buffer.prototype.readUInt32BE = function (offset) {
    return (((this[offset] || 0) * 16777216) + ((this[offset + 1] || 0) << 16) + ((this[offset + 2] || 0) << 8) + (this[offset + 3] || 0)) >>> 0;
  };

  var bufferModule = {
    Buffer: Buffer,
    SlowBuffer: Buffer,
    INSPECT_MAX_BYTES: 50,
    kMaxLength: 536870888,
    constants: { MAX_LENGTH: 536870888, MAX_STRING_LENGTH: 536870888 }
  };

  var path = {};
  path.sep = "/";
  path.delimiter = ":";
  path.isAbsolute = function (p) { return String(p || "").charAt(0) === "/"; };
  function normalizeParts(parts, allowAboveRoot) {
    var out = [];
    for (var i = 0; i < parts.length; i++) {
      var part = parts[i];
      if (!part || part === ".") continue;
      if (part === "..") {
        if (out.length && out[out.length - 1] !== "..") out.pop();
        else if (allowAboveRoot) out.push("..");
      } else {
        out.push(part);
      }
    }
    return out;
  }
  path.normalize = function (p) {
    var value = String(p || "");
    if (!value) return ".";
    var absolute = value.charAt(0) === "/";
    var trailing = value.charAt(value.length - 1) === "/";
    var parts = normalizeParts(value.split("/"), !absolute);
    var out = parts.join("/");
    if (!out && !absolute) out = ".";
    if (out && trailing) out += "/";
    return (absolute ? "/" : "") + out;
  };
  path.join = function () {
    var parts = [];
    for (var i = 0; i < arguments.length; i++) {
      if (arguments[i] !== undefined && arguments[i] !== null && arguments[i] !== "") parts.push(String(arguments[i]));
    }
    return path.normalize(parts.join("/"));
  };
  path.resolve = function () {
    var resolved = "";
    for (var i = arguments.length - 1; i >= -1; i--) {
      var part = i >= 0 ? arguments[i] : "/";
      if (part === undefined || part === null) continue;
      var value = String(part);
      if (!value) continue;
      resolved = value + "/" + resolved;
      if (value.charAt(0) === "/") break;
    }
    return path.normalize(resolved);
  };
  path.dirname = function (p) {
    var value = String(p || "");
    var idx = value.lastIndexOf("/");
    if (idx <= 0) return idx === 0 ? "/" : ".";
    return value.slice(0, idx);
  };
  path.basename = function (p, suffix) {
    var value = String(p || "");
    var base = value.slice(value.lastIndexOf("/") + 1);
    if (suffix && base.slice(-suffix.length) === suffix) base = base.slice(0, base.length - suffix.length);
    return base;
  };
  path.extname = function (p) {
    var base = path.basename(p);
    var idx = base.lastIndexOf(".");
    return idx <= 0 ? "" : base.slice(idx);
  };
  path.relative = function (from, to) {
    var a = path.resolve(from).split("/");
    var b = path.resolve(to).split("/");
    while (a.length && b.length && a[0] === b[0]) { a.shift(); b.shift(); }
    return a.map(function () { return ".."; }).concat(b).join("/") || "";
  };
  path.parse = function (p) {
    var value = String(p || "");
    var root = value.charAt(0) === "/" ? "/" : "";
    var dir = path.dirname(value);
    var base = path.basename(value);
    var ext = path.extname(base);
    return { root: root, dir: dir === "." ? "" : dir, base: base, ext: ext, name: ext ? base.slice(0, -ext.length) : base };
  };
  path.format = function (obj) {
    if (!obj) return "";
    var dir = obj.dir || obj.root || "";
    var base = obj.base || ((obj.name || "") + (obj.ext || ""));
    return dir ? (dir.charAt(dir.length - 1) === "/" ? dir + base : dir + "/" + base) : base;
  };
  path.posix = path;
  path.win32 = path;
  path.toNamespacedPath = function (p) { return p; };

  function QueryString() {}
  QueryString.prototype.escape = encodeURIComponent;
  QueryString.prototype.unescape = function (str) {
    try { return decodeURIComponent(String(str || "")); } catch (e) { return String(str || ""); }
  };
  QueryString.prototype.parse = function (str, sep, eq) {
    var result = {};
    if (!str) return result;
    var s = String(str);
    var separator = sep === undefined ? "&" : String(sep);
    var equals = eq === undefined ? "=" : String(eq);
    var self = this;
    var parts = s.split(separator);
    for (var i = 0; i < parts.length && i < 1000; i++) {
      var part = parts[i];
      if (!part) continue;
      var idx = part.indexOf(equals);
      var key = idx >= 0 ? part.slice(0, idx) : part;
      var value = idx >= 0 ? part.slice(idx + equals.length) : "";
      key = self.unescape(key.replace(/\+/g, " "));
      value = self.unescape(value.replace(/\+/g, " "));
      if (!Object.prototype.hasOwnProperty.call(result, key)) result[key] = value;
      else if (Object.prototype.toString.call(result[key]) === "[object Array]") result[key].push(value);
      else result[key] = [result[key], value];
    }
    return result;
  };
  QueryString.prototype.stringify = function (obj, sep, eq) {
    if (!obj || typeof obj !== "object") return "";
    var separator = sep === undefined ? "&" : String(sep);
    var equals = eq === undefined ? "=" : String(eq);
    var out = [];
    var keys = Object.keys(obj);
    for (var i = 0; i < keys.length; i++) {
      var key = keys[i];
      var value = obj[key];
      if (value === undefined) continue;
      if (Object.prototype.toString.call(value) === "[object Array]") {
        for (var j = 0; j < value.length; j++) {
          if (value[j] !== undefined) out.push(encodeURIComponent(key) + equals + encodeURIComponent(String(value[j])));
        }
      } else {
        out.push(encodeURIComponent(key) + equals + encodeURIComponent(String(value)));
      }
    }
    return out.join(separator);
  };
  var querystring = new QueryString();

  function EventEmitter() {
    this._events = {};
    this._maxListeners = EventEmitter.defaultMaxListeners;
  }
  EventEmitter.defaultMaxListeners = 10;
  EventEmitter.prototype.setMaxListeners = function (n) { this._maxListeners = n; return this; };
  EventEmitter.prototype.getMaxListeners = function () { return this._maxListeners; };
  EventEmitter.prototype.on = EventEmitter.prototype.addListener = function (name, fn) {
    if (typeof fn !== "function") throw new TypeError("listener must be a function");
    if (!this._events) this._events = {};
    if (!this._events[name]) this._events[name] = [];
    this._events[name].push(fn);
    return this;
  };
  EventEmitter.prototype.prependListener = function (name, fn) {
    if (typeof fn !== "function") throw new TypeError("listener must be a function");
    if (!this._events) this._events = {};
    if (!this._events[name]) this._events[name] = [];
    this._events[name].unshift(fn);
    return this;
  };
  EventEmitter.prototype.once = function (name, fn) {
    var self = this;
    function wrapped() {
      self.removeListener(name, wrapped);
      return fn.apply(self, arguments);
    }
    wrapped.listener = fn;
    return this.on(name, wrapped);
  };
  EventEmitter.prototype.prependOnceListener = function (name, fn) {
    var result = this.rawListeners ? null : null;
    var self = this;
    function wrapped() {
      self.removeListener(name, wrapped);
      return fn.apply(self, arguments);
    }
    wrapped.listener = fn;
    result = this.prependListener(name, wrapped);
    return result;
  };
  EventEmitter.prototype.removeListener = EventEmitter.prototype.off = function (name, fn) {
    var list = this._events && this._events[name];
    if (!list) return this;
    for (var i = list.length - 1; i >= 0; i--) {
      if (list[i] === fn || list[i].listener === fn) list.splice(i, 1);
    }
    if (!list.length) delete this._events[name];
    return this;
  };
  EventEmitter.prototype.removeAllListeners = function (name) {
    if (!this._events) return this;
    if (name === undefined) this._events = {};
    else delete this._events[name];
    return this;
  };
  EventEmitter.prototype.listeners = function (name) {
    return (this._events && this._events[name] ? this._events[name] : []).map(function (fn) { return fn.listener || fn; });
  };
  EventEmitter.prototype.rawListeners = function (name) {
    return this._events && this._events[name] ? this._events[name].slice() : [];
  };
  EventEmitter.prototype.listenerCount = function (name) { return this.rawListeners(name).length; };
  EventEmitter.prototype.eventNames = function () { return Object.keys(this._events || {}); };
  EventEmitter.prototype.emit = function (name) {
    var list = this._events && this._events[name] ? this._events[name].slice() : [];
    if (name === "error" && !list.length) {
      var err = arguments[1];
      throw err instanceof Error ? err : new Error(String(err));
    }
    var args = Array.prototype.slice.call(arguments, 1);
    for (var i = 0; i < list.length; i++) list[i].apply(this, args);
    return list.length > 0;
  };
  var eventsModule = EventEmitter;
  eventsModule.EventEmitter = EventEmitter;
  eventsModule.once = function (emitter, name) {
    return new Promise(function (resolve, reject) {
      function onEvent() { cleanup(); resolve(Array.prototype.slice.call(arguments)); }
      function onError(err) { cleanup(); reject(err); }
      function cleanup() {
        if (emitter.removeListener) {
          emitter.removeListener(name, onEvent);
          if (name !== "error") emitter.removeListener("error", onError);
        }
      }
      emitter.once(name, onEvent);
      if (name !== "error") emitter.once("error", onError);
    });
  };

  function inspect(value, depth) {
    var d = depth === undefined ? 1 : depth;
    if (value === null) return "null";
    if (value === undefined) return "undefined";
    if (typeof value === "string") return "'" + value.replace(/\\/g, "\\\\").replace(/'/g, "\\'") + "'";
    if (typeof value === "function") return "[Function " + (value.name || "anonymous") + "]";
    if (typeof value !== "object") return String(value);
    if (Buffer.isBuffer(value)) return "<Buffer " + value.toString("hex").replace(/(..)/g, function (pair) { return pair + " "; }) + ">";
    if (d < 0) return "[Object]";
    try {
      if (Object.prototype.toString.call(value) === "[object Array]") {
        return "[ " + value.map(function (item) { return inspect(item, d - 1); }).join(", ") + " ]";
      }
      var parts = [];
      var keys = Object.keys(value);
      for (var i = 0; i < keys.length; i++) parts.push(keys[i] + ": " + inspect(value[keys[i]], d - 1));
      return "{ " + parts.join(", ") + " }";
    } catch (e) {
      return "[Object]";
    }
  }
  function formatString() {
    var args = Array.prototype.slice.call(arguments);
    if (!args.length) return "";
    var first = args.shift();
    if (typeof first !== "string") {
      return inspect(first) + (args.length ? " " + args.map(function (a) { return inspect(a); }).join(" ") : "");
    }
    var index = 0;
    var text = first.replace(/%[sdjifoO%]/g, function (token) {
      if (token === "%%") return "%";
      if (index >= args.length) return token;
      var value = args[index++];
      if (token === "%s") return String(value);
      if (token === "%d" || token === "%i") return String(parseInt(value, 10));
      if (token === "%f") return String(parseFloat(value));
      if (token === "%j") { try { return JSON.stringify(value); } catch (e) { return "[Circular]"; } }
      return inspect(value);
    });
    while (index < args.length) text += " " + (typeof args[index] === "string" ? args[index] : inspect(args[index])), index++;
    return text;
  }
  var utilModule = {
    format: formatString,
    inspect: inspect,
    inherits: function (ctor, superCtor) {
      ctor.super_ = superCtor;
      ctor.prototype = Object.create(superCtor.prototype, {
        constructor: { value: ctor, enumerable: false, writable: true, configurable: true }
      });
    },
    promisify: function (fn) {
      return function () {
        var args = Array.prototype.slice.call(arguments);
        var self = this;
        return new Promise(function (resolve, reject) {
          args.push(function (err, value) { if (err) reject(err); else resolve(value); });
          try { fn.apply(self, args); } catch (e) { reject(e); }
        });
      };
    },
    deprecate: function (fn) { return fn; },
    isDeepStrictEqual: function (a, b) {
      if (a === b) return true;
      try { return JSON.stringify(a) === JSON.stringify(b); } catch (e) { return false; }
    },
    types: {}
  };

  function AssertionError(message) {
    var err = new Error(message);
    err.name = "AssertionError";
    err.code = "ERR_ASSERTION";
    return err;
  }
  function assert(value, message) {
    if (!value) throw AssertionError(message || "The expression evaluated to a falsy value");
  }
  assert.ok = assert;
  assert.equal = function (a, b, message) { if (a != b) throw AssertionError(message || (String(a) + " == " + String(b))); };
  assert.notEqual = function (a, b, message) { if (a == b) throw AssertionError(message || (String(a) + " != " + String(b))); };
  assert.strictEqual = function (a, b, message) { if (a !== b) throw AssertionError(message || (String(a) + " === " + String(b))); };
  assert.notStrictEqual = function (a, b, message) { if (a === b) throw AssertionError(message || (String(a) + " !== " + String(b))); };
  assert.deepEqual = assert.deepStrictEqual = function (a, b, message) {
    if (JSON.stringify(a) !== JSON.stringify(b)) throw AssertionError(message || "deep equality failed");
  };
  assert.fail = function (message) { throw AssertionError(message || "Failed"); };
  assert.throws = function (fn, expected, message) {
    var thrown = null;
    try { fn(); } catch (e) { thrown = e; }
    if (!thrown) throw AssertionError(message || "Missing expected exception");
    if (expected instanceof RegExp && !expected.test(String(thrown))) throw AssertionError(message || "Unexpected error");
  };
  assert.doesNotThrow = function (fn, message) {
    try { fn(); } catch (e) { throw AssertionError(message || ("Unexpected error: " + e.message)); }
  };

  var osModule = {
    EOL: "\n",
    platform: function () { return "android"; },
    type: function () { return "Linux"; },
    release: function () { return "0.0.0"; },
    arch: function () { return "arm64"; },
    homedir: function () { return "/"; },
    tmpdir: function () { return "/tmp"; },
    endianness: function () { return "LE"; },
    cpus: function () { return []; },
    totalmem: function () { return 0; },
    freemem: function () { return 0; },
    loadavg: function () { return [0, 0, 0]; },
    networkInterfaces: function () { return {}; },
    hostname: function () { return "eta-plugin"; },
    userInfo: function () { return { username: "eta", uid: 0, gid: 0, shell: null, homedir: "/" }; }
  };

  function URLSearchParams(init) {
    this._pairs = [];
    if (init === undefined || init === null) return;
    if (typeof init === "string") {
      var text = init.charAt(0) === "?" ? init.slice(1) : init;
      if (!text) return;
      var self = this;
      var parts = text.split("&");
      for (var i = 0; i < parts.length; i++) {
        if (!parts[i]) continue;
        var idx = parts[i].indexOf("=");
        var key = idx >= 0 ? parts[i].slice(0, idx) : parts[i];
        var value = idx >= 0 ? parts[i].slice(idx + 1) : "";
        this._pairs.push([this._decode(key), this._decode(value)]);
      }
      return;
    }
    if (Object.prototype.toString.call(init) === "[object Array]") {
      for (var j = 0; j < init.length; j++) this.append(init[j][0], init[j][1]);
    } else if (typeof init === "object") {
      var keys = Object.keys(init);
      for (var k = 0; k < keys.length; k++) this.append(keys[k], init[keys[k]]);
    }
  }
  URLSearchParams.prototype._decode = function (value) {
    try { return decodeURIComponent(String(value).replace(/\+/g, " ")); } catch (e) { return String(value); }
  };
  URLSearchParams.prototype.append = function (name, value) { this._pairs.push([String(name), String(value)]); };
  URLSearchParams.prototype.delete = function (name) {
    this._pairs = this._pairs.filter(function (pair) { return pair[0] !== String(name); });
  };
  URLSearchParams.prototype.get = function (name) {
    for (var i = 0; i < this._pairs.length; i++) if (this._pairs[i][0] === String(name)) return this._pairs[i][1];
    return null;
  };
  URLSearchParams.prototype.getAll = function (name) {
    var out = [];
    for (var i = 0; i < this._pairs.length; i++) if (this._pairs[i][0] === String(name)) out.push(this._pairs[i][1]);
    return out;
  };
  URLSearchParams.prototype.has = function (name) { return this.get(name) !== null; };
  URLSearchParams.prototype.set = function (name, value) {
    var key = String(name);
    var changed = false;
    var out = [];
    for (var i = 0; i < this._pairs.length; i++) {
      if (this._pairs[i][0] === key) {
        if (!changed) { out.push([key, String(value)]); changed = true; }
      } else out.push(this._pairs[i]);
    }
    if (!changed) out.push([key, String(value)]);
    this._pairs = out;
  };
  URLSearchParams.prototype.forEach = function (cb, thisArg) {
    for (var i = 0; i < this._pairs.length; i++) cb.call(thisArg, this._pairs[i][1], this._pairs[i][0], this);
  };
  URLSearchParams.prototype.keys = function () { return this._pairs.map(function (p) { return p[0]; }); };
  URLSearchParams.prototype.values = function () { return this._pairs.map(function (p) { return p[1]; }); };
  URLSearchParams.prototype.entries = function () { return this._pairs.map(function (p) { return [p[0], p[1]]; }); };
  URLSearchParams.prototype.toString = function () {
    var out = [];
    for (var i = 0; i < this._pairs.length; i++) {
      out.push(encodeURIComponent(this._pairs[i][0]).replace(/%20/g, "+") + "=" +
        encodeURIComponent(this._pairs[i][1]).replace(/%20/g, "+"));
    }
    return out.join("&");
  };

  function parseUrlParts(input) {
    var raw = String(input || "");
    var hash = "";
    var hashIdx = raw.indexOf("#");
    if (hashIdx >= 0) { hash = raw.slice(hashIdx); raw = raw.slice(0, hashIdx); }
    var search = "";
    var qIdx = raw.indexOf("?");
    if (qIdx >= 0) { search = raw.slice(qIdx); raw = raw.slice(0, qIdx); }
    var protocol = "";
    var pHit = /^([a-zA-Z][a-zA-Z0-9+.-]*:)/.exec(raw);
    if (pHit) { protocol = pHit[1].toLowerCase(); raw = raw.slice(protocol.length); }
    var slashes = false;
    if (raw.slice(0, 2) === "//") { slashes = true; raw = raw.slice(2); }
    var authority = "";
    var pathname = raw;
    if (slashes) {
      var slashIdx = raw.indexOf("/");
      authority = slashIdx >= 0 ? raw.slice(0, slashIdx) : raw;
      pathname = slashIdx >= 0 ? raw.slice(slashIdx) : "";
    }
    var userinfo = "";
    var atIdx = authority.lastIndexOf("@");
    if (atIdx >= 0) { userinfo = authority.slice(0, atIdx); authority = authority.slice(atIdx + 1); }
    var hostname = authority;
    var port = "";
    if (authority.charAt(0) === "[") {
      var close = authority.indexOf("]");
      if (close >= 0) {
        hostname = authority.slice(0, close + 1);
        if (authority.charAt(close + 1) === ":") port = authority.slice(close + 2);
      }
    } else {
      var colon = authority.lastIndexOf(":");
      if (colon >= 0) { hostname = authority.slice(0, colon); port = authority.slice(colon + 1); }
    }
    var username = "";
    var password = "";
    if (userinfo) {
      var ucolon = userinfo.indexOf(":");
      if (ucolon >= 0) { username = userinfo.slice(0, ucolon); password = userinfo.slice(ucolon + 1); }
      else username = userinfo;
    }
    return {
      protocol: protocol, slashes: slashes, username: username, password: password,
      hostname: hostname, port: port, authority: authority, pathname: pathname || (slashes ? "/" : ""),
      search: search, hash: hash, href: String(input || "")
    };
  }

  function EtaURL(input, base) {
    var raw = String(input || "");
    if (base !== undefined && !/^[a-zA-Z][a-zA-Z0-9+.-]*:/.test(raw)) {
      var b = parseUrlParts(base);
      var basePath = b.pathname || "/";
      if (raw.charAt(0) !== "/") {
        var last = basePath.lastIndexOf("/");
        basePath = basePath.slice(0, last + 1) + raw;
      } else basePath = raw;
      raw = b.protocol + "//" + b.hostname + (b.port ? ":" + b.port : "") + basePath;
    }
    var parts = parseUrlParts(raw);
    if (!parts.protocol && raw.charAt(0) !== "/") {
      throw new TypeError("Invalid URL");
    }
    this.protocol = parts.protocol || "http:";
    this.username = parts.username;
    this.password = parts.password;
    this.hostname = parts.hostname;
    this.port = parts.port;
    this.pathname = parts.pathname || "/";
    this.search = parts.search;
    this.hash = parts.hash;
    this.searchParams = new URLSearchParams(parts.search);
  }
  EtaURL.prototype.get_href = function () { return this.toString(); };
  EtaURL.prototype.toString = function () {
    var auth = this.username ? (this.username + (this.password ? ":" + this.password : "") + "@") : "";
    var query = this.searchParams.toString();
    return this.protocol + "//" + auth + this.hostname + (this.port ? ":" + this.port : "") +
      this.pathname + (query ? "?" + query : "") + this.hash;
  };
  EtaURL.prototype.toJSON = function () { return this.toString(); };
  Object.defineProperty(EtaURL.prototype, "href", { get: function () { return this.toString(); }, configurable: true });
  Object.defineProperty(EtaURL.prototype, "host", { get: function () { return this.hostname + (this.port ? ":" + this.port : ""); }, configurable: true });
  Object.defineProperty(EtaURL.prototype, "origin", { get: function () { return this.protocol + "//" + this.host; }, configurable: true });
  Object.defineProperty(EtaURL.prototype, "pathname", {
    get: function () { return this._pathname || "/"; },
    set: function (v) { this._pathname = String(v || "/"); }, configurable: true
  });
  Object.defineProperty(EtaURL.prototype, "search", {
    get: function () { var q = this.searchParams.toString(); return q ? "?" + q : ""; },
    set: function (v) {
      var text = String(v || "").replace(/^\?/, "");
      this.searchParams = new URLSearchParams(text);
    }, configurable: true
  });

  var urlModule = {
    URL: EtaURL,
    URLSearchParams: URLSearchParams,
    parse: function (input, parseQueryString) {
      var parts = parseUrlParts(input);
      var out = {
        protocol: parts.protocol,
        slashes: parts.slashes,
        auth: parts.username ? (parts.username + (parts.password ? ":" + parts.password : "")) : null,
        host: parts.authority || null,
        port: parts.port || null,
        hostname: parts.hostname || null,
        hash: parts.hash || null,
        search: parts.search || null,
        pathname: parts.pathname || null,
        path: (parts.pathname || "") + (parts.search || ""),
        href: parts.href
      };
      if (parseQueryString) {
        out.query = querystring.parse((parts.search || "").replace(/^\?/, ""));
        var outParts = [];
        for (var key in out.query) {
          if (Object.prototype.hasOwnProperty.call(out.query, key)) {
            outParts.push(encodeURIComponent(key) + "=" + encodeURIComponent(String(out.query[key])));
          }
        }
        out.search = outParts.length ? "?" + outParts.join("&") : null;
      } else {
        out.query = (parts.search || "").replace(/^\?/, "") || null;
      }
      return out;
    },
    format: function (obj) {
      if (!obj) return "";
      if (obj instanceof EtaURL) return obj.toString();
      if (typeof obj === "string") return obj;
      var protocol = obj.protocol || "";
      var auth = obj.auth ? obj.auth + "@" : (obj.username ? obj.username + (obj.password ? ":" + obj.password : "") + "@" : "");
      var host = obj.host || ((obj.hostname || "") + (obj.port ? ":" + obj.port : ""));
      var pathname = obj.pathname || "";
      var search = obj.search || (obj.query && typeof obj.query === "object" ? "?" + querystring.stringify(obj.query) : "");
      return protocol + (obj.slashes ? "//" : (host ? "//" : "")) + auth + host + pathname +
        (search && search.charAt(0) !== "?" && search !== "" ? "?" + search : search) + (obj.hash || "");
    },
    resolve: function (from, to) {
      if (!to) return from;
      if (/^[a-zA-Z][a-zA-Z0-9+.-]*:/.test(to)) return to;
      return new EtaURL(to, from).toString();
    }
  };

  function StringDecoder(encoding) {
    this.encoding = normalizeEncoding(encoding);
    this.pending = [];
  }
  StringDecoder.prototype.write = function (buffer) {
    var bytes = Buffer.isBuffer(buffer) ? buffer : Buffer.from(buffer);
    var all = Buffer.concat([bytesFromArray(this.pending), bytes]);
    var cut = all.length;
    if (this.encoding === "utf8") {
      var back = 0;
      while (back < 3 && back < all.length) {
        var b = all[all.length - 1 - back];
        if ((b & 0xc0) === 0x80) { back++; continue; }
        if ((b & 0xe0) === 0xc0) { if (back < 1) cut = all.length - 1 - back; break; }
        if ((b & 0xf0) === 0xe0) { if (back < 2) cut = all.length - 1 - back; break; }
        if ((b & 0xf8) === 0xf0) { if (back < 3) cut = all.length - 1 - back; break; }
        break;
      }
    }
    this.pending = Array.prototype.slice.call(all, cut);
    return all.slice(0, cut).toString(this.encoding);
  };
  StringDecoder.prototype.end = function (buffer) {
    var tail = buffer !== undefined && buffer !== null ? this.write(buffer) : "";
    var rest = this.pending.length ? bytesFromArray(this.pending).toString(this.encoding) : "";
    this.pending = [];
    return tail + rest;
  };
  var stringDecoderModule = { StringDecoder: StringDecoder };

  function Stream() { EventEmitter.call(this); }
  utilModule.inherits(Stream, EventEmitter);
  Stream.prototype.pipe = function (dest, options) {
    var source = this;
    function ondata(chunk) { if (dest.writable !== false && dest.write) dest.write(chunk); }
    source.on("data", ondata);
    source.on("end", function () { if (dest.end) dest.end(); });
    dest.emit("pipe", source);
    return dest;
  };
  function Readable(options) {
    Stream.call(this);
    Stream.call(this);
    this.readable = true;
    this._chunks = [];
    this._ended = false;
  }
  utilModule.inherits(Readable, Stream);
  Readable.prototype.push = function (chunk) {
    if (chunk === null) {
      if (!this._ended) { this._ended = true; this.emit("end"); }
      return false;
    }
    var data = Buffer.isBuffer(chunk) || typeof chunk === "string" ? chunk : String(chunk);
    this.emit("data", data);
    return true;
  };
  Readable.prototype.on = function (name, fn) {
    var result = Stream.prototype.on.call(this, name, fn);
    if (name === "data" && this._paused) this.resume();
    return result;
  };
  Readable.prototype.resume = function () { this._paused = false; return this; };
  Readable.prototype.pause = function () { this._paused = true; return this; };
  Readable.prototype.setEncoding = function () { return this; };
  Readable.prototype.pipe = Stream.prototype.pipe;

  function Writable(options) {
    Stream.call(this);
    this.writable = true;
    this._ended = false;
    this._finished = false;
  }
  utilModule.inherits(Writable, Stream);
  Writable.prototype.write = function (chunk, encoding, cb) {
    if (typeof encoding === "function") { cb = encoding; encoding = undefined; }
    var self = this;
    if (this._write) {
      this._write(chunk, encoding || "utf8", function (err) {
        if (cb) cb(err);
        self.emit("drain");
      });
    } else {
      if (cb) cb();
    }
    return true;
  };
  Writable.prototype.end = function (chunk, encoding, cb) {
    if (typeof chunk === "function") { cb = chunk; chunk = undefined; }
    if (typeof encoding === "function") { cb = encoding; encoding = undefined; }
    if (chunk !== undefined && chunk !== null) this.write(chunk, encoding);
    this._ended = true;
    if (!this._finished) { this._finished = true; this.emit("finish"); if (cb) cb(); }
    return this;
  };
  Writable.prototype.cork = function () {};
  Writable.prototype.uncork = function () {};
  Writable.prototype.destroy = function (err) { if (err) this.emit("error", err); this.emit("close"); return this; };

  function Duplex(options) {
    Readable.call(this, options);
    Writable.call(this, options);
  }
  utilModule.inherits(Duplex, Readable);
  Duplex.prototype.write = Writable.prototype.write;
  Duplex.prototype.end = Writable.prototype.end;
  Duplex.prototype.destroy = Writable.prototype.destroy;

  function Transform(options) {
    Duplex.call(this, options);
  }
  utilModule.inherits(Transform, Duplex);
  Transform.prototype._write = function (chunk, encoding, cb) {
    var self = this;
    if (this._transform) {
      this._transform(chunk, encoding, function (err, data) {
        if (data !== undefined && data !== null) self.push(data);
        if (err) self.emit("error", err);
        cb(err);
      });
    } else {
      cb();
    }
  };
  Transform.prototype._flush = function (cb) { cb(); };
  Transform.prototype.push = Readable.prototype.push;

  function PassThrough(options) { Transform.call(this, options); }
  utilModule.inherits(PassThrough, Transform);
  PassThrough.prototype._transform = function (chunk, encoding, cb) { cb(null, chunk); };

  var streamModule = {
    Stream: Stream,
    Readable: Readable,
    Writable: Writable,
    Duplex: Duplex,
    Transform: Transform,
    PassThrough: PassThrough,
    pipeline: function () {
      var streams = Array.prototype.slice.call(arguments, 0, arguments.length - 1);
      for (var i = 0; i + 1 < streams.length; i++) streams[i].pipe(streams[i + 1]);
      return streams[streams.length - 1];
    }
  };
  streamModule.Readable.prototype.pipe = Stream.prototype.pipe;

  var __etaTimers = [];
  var __etaTimerSeq = 1;
  var __etaVirtualNow = Date.now();
  var __etaMicrotasks = [];
  var __etaAsyncState = null;
  var __etaAsyncSteps = 0;

  function __etaFormatError(error) {
    if (error && typeof error === "object") {
      var message = typeof error.message === "string" && error.message ? error.message : String(error);
      if (error.code && message.indexOf(String(error.code)) < 0) {
        message = String(error.code) + ": " + message;
      }
      return message;
    }
    return String(error);
  }
  function __etaSafeStringify(value) {
    var encoded = JSON.stringify(value === undefined ? null : value);
    return encoded === undefined ? "null" : encoded;
  }
  function __etaAddTimer(fn, delay, args, repeat) {
    if (typeof fn !== "function") throw new TypeError("timer callback must be a function");
    var ms = Number(delay);
    if (!isFinite(ms) || ms < 0) ms = 0;
    var id = __etaTimerSeq++;
    __etaTimers.push({
      id: id,
      fn: fn,
      args: args,
      interval: repeat ? Math.max(ms, 1) : null,
      due: __etaVirtualNow + (repeat ? Math.max(ms, 1) : ms),
      cancelled: false
    });
    return id;
  }
  function setTimeout(fn, delay) {
    return __etaAddTimer(fn, delay, Array.prototype.slice.call(arguments, 2), false);
  }
  function setInterval(fn, delay) {
    return __etaAddTimer(fn, delay, Array.prototype.slice.call(arguments, 2), true);
  }
  function setImmediate(fn) {
    return __etaAddTimer(fn, 0, Array.prototype.slice.call(arguments, 1), false);
  }
  function clearTimeout(id) {
    for (var i = 0; i < __etaTimers.length; i++) {
      if (__etaTimers[i].id === id) { __etaTimers[i].cancelled = true; return; }
    }
  }
  var clearInterval = clearTimeout;
  var clearImmediate = clearTimeout;
  function queueMicrotask(fn) {
    if (typeof fn !== "function") throw new TypeError("queueMicrotask callback must be a function");
    __etaMicrotasks.push(fn);
  }
  function __etaDrainMicrotasks(limit) {
    var count = 0;
    while (__etaMicrotasks.length > 0 && count < limit) {
      var fn = __etaMicrotasks.shift();
      count++;
      fn();
    }
    return count;
  }
  function __etaFlushMicrotasksSync() {
    try {
      __etaDrainMicrotasks(256);
    } catch (error) {
      throw error;
    }
  }
  function __etaAsyncReject(error) {
    if (__etaAsyncState && __etaAsyncState.state === "pending") {
      __etaAsyncState.state = "rejected";
      __etaAsyncState.error = __etaFormatError(error);
    }
  }
  function __etaNextTimer() {
    var best = -1;
    for (var i = 0; i < __etaTimers.length; i++) {
      var item = __etaTimers[i];
      if (item.cancelled) continue;
      if (best < 0 || item.due < __etaTimers[best].due) best = i;
    }
    if (best < 0) return null;
    var timer = __etaTimers[best];
    if (timer.interval !== null) {
      __etaVirtualNow = Math.max(__etaVirtualNow, timer.due);
      timer.due = __etaVirtualNow + timer.interval;
    } else {
      __etaVirtualNow = Math.max(__etaVirtualNow, timer.due);
      __etaTimers.splice(best, 1);
    }
    return timer;
  }
  function __etaFinish(value) {
    __etaAsyncState = null;
    if (value && (typeof value === "object" || typeof value === "function") && typeof value.then === "function") {
      __etaAsyncState = { state: "pending", value: undefined, error: "" };
      try {
        value.then(function (resolved) {
          if (__etaAsyncState && __etaAsyncState.state === "pending") {
            __etaAsyncState.state = "fulfilled";
            __etaAsyncState.value = resolved;
          }
        }, function (rejected) {
          __etaAsyncReject(rejected);
        });
      } catch (error) {
        __etaAsyncReject(error);
      }
      return "__ETA_ASYNC_PENDING__";
    }
    __etaFlushMicrotasksSync();
    return __etaSafeStringify(value);
  }
  function __etaAsyncStep() {
    __etaAsyncSteps++;
    var state = __etaAsyncState;
    if (!state) return "I";
    if (state.state === "fulfilled") {
      try { return "F" + __etaSafeStringify(state.value); }
      catch (error) { state.state = "rejected"; state.error = __etaFormatError(error); }
    }
    if (state.state === "rejected") return "R" + (state.error || "async task rejected");
    var progressed = false;
    if (__etaMicrotasks.length > 0) {
      try {
        var count = __etaDrainMicrotasks(256);
        if (count > 0) progressed = true;
      } catch (error) {
        __etaAsyncReject(error);
        return "R" + (state.error || "async microtask failed");
      }
    }
    if (state.state === "fulfilled") {
      try { return "F" + __etaSafeStringify(state.value); }
      catch (error) { return "R" + __etaFormatError(error); }
    }
    if (state.state === "rejected") return "R" + (state.error || "async task rejected");
    if (__etaMicrotasks.length > 0) return "W";
    var timer = __etaNextTimer();
    if (timer) {
      progressed = true;
      try {
        timer.fn.apply(null, timer.args || []);
      } catch (error) {
        __etaAsyncReject(error);
      }
      if (state.state === "fulfilled") {
        try { return "F" + __etaSafeStringify(state.value); }
        catch (error) { return "R" + __etaFormatError(error); }
      }
      if (state.state === "rejected") return "R" + (state.error || "async task rejected");
    }
    if (progressed || __etaMicrotasks.length > 0) return "W";
    return "I";
  }
  function __etaAsyncReset() {
    __etaTimers = [];
    __etaMicrotasks = [];
    __etaAsyncState = null;
    __etaAsyncSteps = 0;
    __etaVirtualNow = Date.now();
  }

  var process = {
    platform: "android",
    arch: "arm64",
    version: "v22.0.0-eta",
    versions: { node: "22.0.0-eta", etaNodeCompat: "0.5.0", v8: "native" },
    env: {},
    argv: ["eta"],
    execArgv: [],
    execPath: "eta",
    exitCode: 0,
    pid: 1,
    title: "eta-plugin",
    cwd: function () { return "/"; },
    chdir: function () { throw unsupported("process.chdir", "V8 plugins have no writable process cwd"); },
    nextTick: function (fn) {
      var args = Array.prototype.slice.call(arguments, 1);
      if (typeof fn === "function") fn.apply(null, args);
    },
    hrtime: function (previous) {
      var now = Date.now();
      var sec = Math.floor(now / 1000);
      var nano = (now % 1000) * 1000000;
      if (previous) { sec -= previous[0]; nano -= previous[1]; if (nano < 0) { sec -= 1; nano += 1000000000; } }
      return [sec, nano];
    },
    memoryUsage: function () { return { rss: 0, heapTotal: 0, heapUsed: 0, external: 0, arrayBuffers: 0 }; },
    uptime: function () { return Date.now() / 1000; },
    exit: function (code) { var e = new Error("NODE_PROCESS_EXIT: " + (code === undefined ? 0 : code)); e.code = "NODE_PROCESS_EXIT"; throw e; },
    on: function () { return process; },
    once: function () { return process; },
    off: function () { return process; },
    addListener: function () { return process; },
    removeListener: function () { return process; },
    emit: function () { return false; },
    emitWarning: function () {},
    binding: function (name) { throw unsupported("process.binding('" + name + "')", "internal Node bindings are not available"); }
  };

  function __etaAbortError(reason) {
    if (reason && typeof reason === "object" && reason.name) return reason;
    var error = new Error(reason === undefined ? "The operation was aborted" : String(reason));
    error.name = "AbortError";
    error.code = "ABORT_ERR";
    return error;
  }
  function __etaFetchError(code, message) {
    var error = new Error((code ? code + ": " : "") + message);
    error.code = code || "FETCH_FAILED";
    return error;
  }
  function AbortSignal() {
    this.aborted = false;
    this.reason = undefined;
    this.onabort = null;
    this._listeners = [];
  }
  AbortSignal.prototype.addEventListener = function (type, listener) {
    if (type === "abort" && typeof listener === "function" && this._listeners.indexOf(listener) < 0) {
      this._listeners.push(listener);
    }
  };
  AbortSignal.prototype.removeEventListener = function (type, listener) {
    if (type !== "abort") return;
    var index = this._listeners.indexOf(listener);
    if (index >= 0) this._listeners.splice(index, 1);
  };
  AbortSignal.prototype.throwIfAborted = function () {
    if (this.aborted) throw (this.reason || __etaAbortError());
  };
  AbortSignal.abort = function (reason) {
    var controller = new AbortController();
    controller.abort(reason);
    return controller.signal;
  };
  AbortSignal.timeout = function (ms) {
    var controller = new AbortController();
    var timeoutMs = Number(ms);
    if (!isFinite(timeoutMs) || timeoutMs < 0) timeoutMs = 0;
    setTimeout(function () {
      controller.abort(__etaAbortError("The operation timed out"));
    }, timeoutMs);
    return controller.signal;
  };
  function AbortController() {
    this.signal = new AbortSignal();
  }
  AbortController.prototype.abort = function (reason) {
    var signal = this.signal;
    if (signal.aborted) return;
    signal.aborted = true;
    signal.reason = reason === undefined ? __etaAbortError() : (reason && reason.name ? reason : __etaAbortError(reason));
    var listeners = signal._listeners.slice();
    for (var i = 0; i < listeners.length; i++) {
      try { listeners[i].call(signal, { type: "abort", target: signal }); } catch (error) {}
    }
    if (typeof signal.onabort === "function") {
      try { signal.onabort.call(signal, { type: "abort", target: signal }); } catch (error) {}
    }
  };
  function EtaHeaders(init) {
    this._map = {};
    if (init === undefined || init === null) return;
    if (init instanceof EtaHeaders) {
      init.forEach(function (value, name) { this.set(name, value); }, this);
      return;
    }
    if (typeof init === "string") {
      var lines = init.split(/\r?\n/);
      for (var i = 0; i < lines.length; i++) {
        var line = lines[i];
        var colon = line.indexOf(":");
        if (colon > 0) this.append(line.slice(0, colon), line.slice(colon + 1));
      }
      return;
    }
    if (typeof init === "object" && typeof init.length === "number") {
      for (var j = 0; j < init.length; j++) {
        var pair = init[j];
        if (pair && pair.length >= 2) this.append(pair[0], pair[1]);
      }
      return;
    }
    if (typeof init === "object") {
      var keys = Object.keys(init);
      for (var k = 0; k < keys.length; k++) this.set(keys[k], init[keys[k]]);
    }
  }
  EtaHeaders.prototype._name = function (name) { return String(name || "").trim().toLowerCase(); };
  EtaHeaders.prototype.set = function (name, value) {
    var key = this._name(name);
    if (!key) throw new TypeError("Header name must not be empty");
    this._map[key] = String(value === undefined ? "" : value).trim();
  };
  EtaHeaders.prototype.append = function (name, value) {
    var key = this._name(name);
    if (!key) throw new TypeError("Header name must not be empty");
    var text = String(value === undefined ? "" : value).trim();
    this._map[key] = hasOwn(this._map, key) ? this._map[key] + ", " + text : text;
  };
  EtaHeaders.prototype.get = function (name) {
    var key = this._name(name);
    return hasOwn(this._map, key) ? this._map[key] : null;
  };
  EtaHeaders.prototype.has = function (name) { return hasOwn(this._map, this._name(name)); };
  EtaHeaders.prototype.delete = function (name) { delete this._map[this._name(name)]; };
  EtaHeaders.prototype.forEach = function (callback, thisArg) {
    var keys = Object.keys(this._map).sort();
    for (var i = 0; i < keys.length; i++) callback.call(thisArg, this._map[keys[i]], keys[i], this);
  };
  EtaHeaders.prototype.entries = function () {
    var items = [];
    this.forEach(function (value, name) { items.push([name, value]); });
    return items[Symbol.iterator] ? items[Symbol.iterator]() : items;
  };
  EtaHeaders.prototype.keys = function () {
    var items = [];
    this.forEach(function (value, name) { items.push(name); });
    return items[Symbol.iterator] ? items[Symbol.iterator]() : items;
  };
  EtaHeaders.prototype.values = function () {
    var items = [];
    this.forEach(function (value) { items.push(value); });
    return items[Symbol.iterator] ? items[Symbol.iterator]() : items;
  };
  if (typeof Symbol !== "undefined" && Symbol.iterator) {
    EtaHeaders.prototype[Symbol.iterator] = EtaHeaders.prototype.entries;
  }
  function __etaStatusText(status) {
    var texts = {
      200: "OK", 201: "Created", 202: "Accepted", 204: "No Content", 206: "Partial Content",
      301: "Moved Permanently", 302: "Found", 303: "See Other", 304: "Not Modified", 307: "Temporary Redirect", 308: "Permanent Redirect",
      400: "Bad Request", 401: "Unauthorized", 403: "Forbidden", 404: "Not Found", 405: "Method Not Allowed",
      408: "Request Timeout", 409: "Conflict", 413: "Payload Too Large", 415: "Unsupported Media Type",
      422: "Unprocessable Entity", 429: "Too Many Requests", 500: "Internal Server Error",
      501: "Not Implemented", 502: "Bad Gateway", 503: "Service Unavailable", 504: "Gateway Timeout"
    };
    return texts[status] || "";
  }
  function EtaResponse(status, statusText, headers, body, url) {
    this.status = Number(status) || 0;
    this.statusText = typeof statusText === "string" ? statusText : __etaStatusText(this.status);
    this.ok = this.status >= 200 && this.status < 300;
    this.headers = headers instanceof EtaHeaders ? headers : new EtaHeaders(headers);
    this._body = body === undefined || body === null ? "" : String(body);
    this.bodyUsed = false;
    this.url = url || "";
    this.redirected = false;
    this.type = "basic";
  }
  EtaResponse.prototype.text = function () {
    this.bodyUsed = true;
    return Promise.resolve(this._body);
  };
  EtaResponse.prototype.json = function () {
    this.bodyUsed = true;
    var text = this._body;
    return new Promise(function (resolve) { resolve(JSON.parse(text)); });
  };
  EtaResponse.prototype.arrayBuffer = function () {
    this.bodyUsed = true;
    var bytes = new TextEncoder().encode(this._body);
    var copy = new Uint8Array(bytes.length);
    copy.set(bytes);
    return Promise.resolve(copy.buffer);
  };
  EtaResponse.prototype.clone = function () {
    return new EtaResponse(this.status, this.statusText, new EtaHeaders(this.headers), this._body, this.url);
  };
  EtaResponse.json = function (data, init) {
    var options = init || {};
    var headers = new EtaHeaders(options.headers);
    if (!headers.has("content-type")) headers.set("content-type", "application/json");
    return new EtaResponse(options.status || 200, options.statusText || "OK", headers, JSON.stringify(data), "");
  };
  function __etaNormalizeRequestBody(body, headers) {
    if (body === undefined || body === null) return body;
    if (typeof body === "string") return body;
    if (typeof URLSearchParams !== "undefined" && body instanceof URLSearchParams) {
      if (!headers.has("content-type")) headers.set("content-type", "application/x-www-form-urlencoded;charset=UTF-8");
      return body.toString();
    }
    if (typeof Buffer !== "undefined" && typeof Buffer.isBuffer === "function" && Buffer.isBuffer(body)) {
      return body.toString("utf8");
    }
    if (typeof Uint8Array !== "undefined" && body instanceof Uint8Array) {
      return new TextDecoder().decode(body);
    }
    if (typeof body === "object") {
      if (!headers.has("content-type")) headers.set("content-type", "application/json");
      return body;
    }
    return String(body);
  }
  function EtaRequest(input, init) {
    var options = init || {};
    var source = input instanceof EtaRequest ? input : null;
    if (source) {
      this.url = source.url;
      this.method = source.method;
      this.headers = new EtaHeaders(source.headers);
      this.body = source.body;
      this.signal = source.signal;
      this.delayMs = source.delayMs;
    } else {
      if (typeof input === "string") this.url = input;
      else if (input && typeof input.href === "string") this.url = input.href;
      else if (input && typeof input.url === "string") this.url = input.url;
      else this.url = String(input === undefined ? "" : input);
      this.method = "GET";
      this.headers = new EtaHeaders();
      this.body = undefined;
      this.signal = undefined;
      this.delayMs = undefined;
      if (input && typeof input === "object" && !(typeof input.href === "string")) {
        if (input.method) this.method = String(input.method).toUpperCase();
        if (input.headers) this.headers = new EtaHeaders(input.headers);
        if (input.body !== undefined) this.body = input.body;
        if (input.signal) this.signal = input.signal;
        if (input.delayMs !== undefined) this.delayMs = input.delayMs;
      }
    }
    var request = this;
    if (options.method !== undefined) request.method = String(options.method).toUpperCase();
    if (options.headers !== undefined) request.headers = new EtaHeaders(options.headers);
    if (options.body !== undefined) request.body = options.body;
    if (options.signal !== undefined) request.signal = options.signal;
    if (options.delayMs !== undefined) request.delayMs = options.delayMs;
    request.method = String(request.method || "GET").toUpperCase();
    request.body = __etaNormalizeRequestBody(request.body, request.headers);
    request.url = String(request.url || "").trim();
  }
  function fetch(input, init) {
    return new Promise(function (resolve, reject) {
      var request;
      try {
        request = new EtaRequest(input, init);
      } catch (error) {
        reject(error);
        return;
      }
      var signal = request.signal;
      if (signal && signal.aborted) {
        reject(signal.reason || __etaAbortError());
        return;
      }
      var headerMap = {};
      request.headers.forEach(function (value, name) { headerMap[name] = value; });
      var payload = { method: request.method, url: request.url };
      if (Object.keys(headerMap).length > 0) payload.headers = headerMap;
      if (request.body !== undefined && request.body !== null && request.method !== "GET" && request.method !== "HEAD") {
        payload.body = request.body;
      }
      if (request.delayMs !== undefined && request.delayMs !== null) payload.delayMs = request.delayMs;
      var raw;
      try {
        if (typeof hostCall !== "function") {
          throw __etaFetchError("HOST_CALL_UNAVAILABLE", "hostCall is unavailable in this runtime");
        }
        raw = hostCall("http.request", JSON.stringify(payload));
      } catch (error) {
        reject(error && error.name === "AbortError" ? error : __etaFetchError(error && error.code ? error.code : "FETCH_FAILED", error && error.message ? error.message : String(error)));
        return;
      }
      if (signal && signal.aborted) {
        reject(signal.reason || __etaAbortError());
        return;
      }
      var envelope;
      try {
        envelope = JSON.parse(String(raw));
      } catch (error) {
        reject(__etaFetchError("FETCH_RESPONSE_INVALID", "host returned an invalid HTTP envelope"));
        return;
      }
      if (!envelope || envelope.ok !== true || !envelope.result) {
        var info = (envelope && envelope.error) || {};
        reject(__etaFetchError(info.code || "FETCH_FAILED", info.message || "HTTP request failed"));
        return;
      }
      var result = envelope.result;
      var status = Number(result.status) || 0;
      var headers = new EtaHeaders();
      if (typeof result.contentType === "string" && result.contentType) headers.set("content-type", result.contentType);
      var response = new EtaResponse(status, __etaStatusText(status), headers, result.body === undefined || result.body === null ? "" : String(result.body), request.url);
      if (signal && signal.aborted) {
        reject(signal.reason || __etaAbortError());
        return;
      }
      resolve(response);
    });
  }
  var timersModule = {
    setTimeout: setTimeout,
    clearTimeout: clearTimeout,
    setInterval: setInterval,
    clearInterval: clearInterval,
    setImmediate: setImmediate,
    clearImmediate: clearImmediate,
    queueMicrotask: queueMicrotask
  };

  function __etaTimerPromise(kind) {
    return function (delayOrValue, valueOrOptions, maybeOptions) {
      var delay = 0;
      var value = undefined;
      var options = undefined;
      if (kind === "timeout") {
        delay = Number(delayOrValue);
        if (!isFinite(delay) || delay < 0) delay = 0;
        value = valueOrOptions;
        options = maybeOptions;
      } else {
        value = delayOrValue;
        options = valueOrOptions;
      }
      return new Promise(function (resolve, reject) {
        var signal = options && options.signal;
        if (signal && signal.aborted) {
          reject(signal.reason || __etaAbortError());
          return;
        }
        var settled = false;
        function onAbort() {
          if (settled) return;
          settled = true;
          clearTimeout(timer);
          reject(signal.reason || __etaAbortError());
        }
        var timer = setTimeout(function () {
          if (settled) return;
          settled = true;
          if (signal && typeof signal.removeEventListener === "function") {
            signal.removeEventListener("abort", onAbort);
          }
          resolve(value);
        }, delay);
        if (signal && typeof signal.addEventListener === "function") {
          signal.addEventListener("abort", onAbort);
        }
      });
    };
  }
  var timersPromisesModule = {
    setTimeout: __etaTimerPromise("timeout"),
    setImmediate: __etaTimerPromise("immediate"),
    scheduler: {
      wait: function (delay, options) {
        return timersPromisesModule.setTimeout(delay, undefined, options);
      }
    }
  };

  var moduleModule = {
    builtinModules: ["assert", "buffer", "events", "module", "os", "path", "process", "querystring", "stream", "string_decoder", "timers", "timers/promises", "url", "util"],
    isBuiltin: function (name) {
      var clean = String(name || "").replace(/^node:/, "");
      return moduleModule.builtinModules.indexOf(clean) >= 0;
    }
  };

  var builtins = {
    assert: assert,
    buffer: bufferModule,
    events: eventsModule,
    module: moduleModule,
    os: osModule,
    path: path,
    process: process,
    querystring: querystring,
    stream: streamModule,
    string_decoder: stringDecoderModule,
    timers: timersModule,
    "timers/promises": timersPromisesModule,
    url: urlModule,
    util: utilModule
  };

  var moduleSources = {};
  var moduleCache = {};
  var mainModule = { id: "__entry__.js", filename: "__entry__.js", exports: {}, loaded: false, children: [], paths: [] };

  function hasOwn(obj, key) {
    return Object.prototype.hasOwnProperty.call(obj, key);
  }
  function normalizeModulePath(value) {
    var parts = String(value || "").replace(/\\/g, "/").split("/");
    var out = [];
    for (var i = 0; i < parts.length; i++) {
      var part = parts[i];
      if (!part || part === ".") continue;
      if (part === "..") { if (out.length) out.pop(); continue; }
      out.push(part);
    }
    return out.join("/");
  }
  function dirnameOf(value) {
    var path = String(value || "");
    var idx = path.lastIndexOf("/");
    return idx <= 0 ? "" : path.slice(0, idx);
  }
  function joinModulePath(base, request) {
    return normalizeModulePath((base ? base + "/" : "") + request);
  }
  function hasModuleSource(path) {
    return hasOwn(moduleSources, path);
  }
  function findModuleCandidate(candidate) {
    if (!candidate) return null;
    if (hasModuleSource(candidate)) return candidate;
    if (hasModuleSource(candidate + ".js")) return candidate + ".js";
    if (hasModuleSource(candidate + ".cjs")) return candidate + ".cjs";
    if (hasModuleSource(candidate + ".mjs")) return candidate + ".mjs";
    if (hasModuleSource(candidate + ".json")) return candidate + ".json";
    var packagePath = candidate + "/package.json";
    if (hasModuleSource(packagePath)) {
      try {
        var pkg = JSON.parse(moduleSources[packagePath]);
        var main = pkg && typeof pkg.main === "string" && pkg.main ? pkg.main : "index.js";
        var resolved = findModuleCandidate(joinModulePath(candidate, main));
        if (resolved) return resolved;
      } catch (e) {}
    }
    if (hasModuleSource(candidate + "/index.js")) return candidate + "/index.js";
    if (hasModuleSource(candidate + "/index.cjs")) return candidate + "/index.cjs";
    if (hasModuleSource(candidate + "/index.mjs")) return candidate + "/index.mjs";
    if (hasModuleSource(candidate + "/index.json")) return candidate + "/index.json";
    return null;
  }
  function resolveModuleId(request, fromPath) {
    if (request.charAt(0) === "/") {
      return findModuleCandidate(normalizeModulePath(request));
    }
    if (request === "." || request === ".." || request.indexOf("./") === 0 || request.indexOf("../") === 0) {
      return findModuleCandidate(joinModulePath(dirnameOf(fromPath), request));
    }
    var direct = findModuleCandidate(normalizeModulePath(request));
    if (direct) return direct;
    var dir = dirnameOf(fromPath);
    while (true) {
      var candidate = joinModulePath(dir, "node_modules/" + request);
      var hit = findModuleCandidate(candidate);
      if (hit) return hit;
      if (!dir) break;
      var parent = dirnameOf(dir);
      if (parent === dir) break;
      dir = parent;
    }
    return null;
  }
  function etaEsmError(path, message) {
    var error = new Error("ERR_ESM_TRANSFORM_FAILED: " + path + ": " + message);
    error.code = "ERR_ESM_TRANSFORM_FAILED";
    return error;
  }
  function etaSkipString(source, index) {
    var quote = source.charAt(index);
    var i = index + 1;
    while (i < source.length) {
      var ch = source.charAt(i);
      if (ch === "\\") { i += 2; continue; }
      if (ch === quote) return i + 1;
      i++;
    }
    return source.length;
  }
  function etaSkipTemplate(source, index) {
    var i = index + 1;
    while (i < source.length) {
      var ch = source.charAt(i);
      if (ch === "\\") { i += 2; continue; }
      if (ch === "`") return i + 1;
      if (ch === String.fromCharCode(36) && source.charAt(i + 1) === "{") {
        i += 2;
        var depth = 1;
        while (i < source.length && depth > 0) {
          var c = source.charAt(i);
          if (c === "'" || c === "\"") { i = etaSkipString(source, i); continue; }
          if (c === "`") { i = etaSkipTemplate(source, i); continue; }
          if (c === "{") depth++;
          else if (c === "}") depth--;
          i++;
        }
        continue;
      }
      i++;
    }
    return source.length;
  }
  function etaSkipComment(source, index) {
    if (source.charAt(index) !== "/") return index;
    var next = source.charAt(index + 1);
    if (next === "/") {
      var i = index + 2;
      while (i < source.length && source.charAt(i) !== "\n") i++;
      return i;
    }
    if (next === "*") {
      var end = source.indexOf("*/", index + 2);
      return end < 0 ? source.length : end + 2;
    }
    return index;
  }
  function etaScanStatementEnd(source, index, allowNewline) {
    var len = source.length;
    var i = index;
    var brace = 0, paren = 0, bracket = 0;
    var lastToken = "";
    while (i < len) {
      var ch = source.charAt(i);
      if (ch === "'" || ch === "\"") { i = etaSkipString(source, i); lastToken = "str"; continue; }
      if (ch === "`") { i = etaSkipTemplate(source, i); lastToken = "str"; continue; }
      if (ch === "/" && (source.charAt(i + 1) === "/" || source.charAt(i + 1) === "*")) {
        i = etaSkipComment(source, i); continue;
      }
      if (ch === "{") { brace++; lastToken = "{"; i++; continue; }
      if (ch === "}") { brace--; lastToken = "}"; i++; continue; }
      if (ch === "(") { paren++; lastToken = "("; i++; continue; }
      if (ch === ")") { paren--; lastToken = ")"; i++; continue; }
      if (ch === "[") { bracket++; lastToken = "["; i++; continue; }
      if (ch === "]") { bracket--; lastToken = "]"; i++; continue; }
      if (brace === 0 && paren === 0 && bracket === 0) {
        if (ch === ";") return i + 1;
        if (allowNewline && ch === "\n") {
          var t = lastToken;
          if (!(t === "=" || t === "+" || t === "-" || t === "*" || t === "/" || t === "," || t === "(" ||
                t === "[" || t === "{" || t === "?" || t === ":" || t === "|" || t === "&" || t === "!" ||
                t === "." || t === "\"&\"" || t === "||" || t === "&&" || t === "=>")) {
            return i + 1;
          }
        }
      }
      if (!/\s/.test(ch)) lastToken = ch;
      i++;
    }
    return len;
  }
  function etaScanDeclarationEnd(source, index) {
    var len = source.length;
    var i = index;
    var paren = 0, bracket = 0;
    while (i < len) {
      var ch = source.charAt(i);
      if (ch === "'" || ch === "\"") { i = etaSkipString(source, i); continue; }
      if (ch === "`") { i = etaSkipTemplate(source, i); continue; }
      if (ch === "/" && (source.charAt(i + 1) === "/" || source.charAt(i + 1) === "*")) { i = etaSkipComment(source, i); continue; }
      if (ch === "(") paren++;
      else if (ch === ")") paren--;
      else if (ch === "[") bracket++;
      else if (ch === "]") bracket--;
      else if (ch === "{" && paren === 0 && bracket === 0) break;
      i++;
    }
    if (i >= len) return len;
    var depth = 0;
    while (i < len) {
      var c = source.charAt(i);
      if (c === "'" || c === "\"") { i = etaSkipString(source, i); continue; }
      if (c === "`") { i = etaSkipTemplate(source, i); continue; }
      if (c === "/" && (source.charAt(i + 1) === "/" || source.charAt(i + 1) === "*")) { i = etaSkipComment(source, i); continue; }
      if (c === "{") depth++;
      else if (c === "}") { depth--; if (depth === 0) { i++; if (source.charAt(i) === ";") i++; return i; } }
      i++;
    }
    return len;
  }
  function etaSplitTopLevel(text, separator) {
    var parts = [];
    var current = "";
    var brace = 0, paren = 0, bracket = 0;
    var i = 0;
    while (i < text.length) {
      var ch = text.charAt(i);
      if (ch === "'" || ch === "\"") {
        var end = etaSkipString(text, i);
        current += text.slice(i, end); i = end; continue;
      }
      if (ch === "`") { var endT = etaSkipTemplate(text, i); current += text.slice(i, endT); i = endT; continue; }
      if (ch === "{") brace++; else if (ch === "}") brace--;
      else if (ch === "(") paren++; else if (ch === ")") paren--;
      else if (ch === "[") bracket++; else if (ch === "]") bracket--;
      if (ch === separator && brace === 0 && paren === 0 && bracket === 0) { parts.push(current); current = ""; i++; continue; }
      current += ch; i++;
    }
    parts.push(current);
    return parts;
  }
  function etaValidIdentifier(name) {
    if (!name) return false;
    var first = name.charAt(0);
    if (!/[A-Za-z_]/.test(first)) return false;
    return /^[A-Za-z_][A-Za-z0-9_]*/.test(name) && name.length === name.match(/^[A-Za-z_][A-Za-z0-9_]*/)[0].length;
  }
  function etaNamedImports(clause, holder, lines) {
    var inside = clause.trim();
    if (inside.charAt(0) !== "{" || inside.slice(-1) !== "}") throw etaEsmError(holder.path, "unsupported import clause: " + clause);
    var items = etaSplitTopLevel(inside.slice(1, -1), ",");
    for (var i = 0; i < items.length; i++) {
      var item = items[i].trim();
      if (!item) continue;
      var asIndex = item.indexOf(" as ");
      var orig = (asIndex >= 0 ? item.slice(0, asIndex) : item).trim();
      var local = (asIndex >= 0 ? item.slice(asIndex + 4) : item).trim();
      if (!etaValidIdentifier(orig) || !etaValidIdentifier(local)) throw etaEsmError(holder.path, "invalid named import: " + item);
      lines.push("var " + local + " = " + holder.varName + "[" + JSON.stringify(orig) + "];");
    }
  }
  function etaImportStatement(stmt, holder) {
    var text = stmt.trim();
    if (text.charAt(text.length - 1) === ";") text = text.slice(0, -1).trim();
    var side = /^import\s*(['"])([^'"]+)\1/.exec(text);
    if (side) {
      return "require(" + JSON.stringify(side[2]) + ");";
    }
    var match = /^import\s+([\s\S]+?)\s+from\s+(['"])([^'"]+)\2/.exec(text);
    if (!match) throw etaEsmError(holder.path, "unsupported import statement: " + text.slice(0, 80));
    var clause = match[1].trim();
    var varName = "__etaImport" + (holder.counter++);
    var lines = ["var " + varName + " = require(" + JSON.stringify(match[3]) + ");"];
    var sub = { path: holder.path, varName: varName, counter: holder.counter };
    if (clause.indexOf("*") === 0) {
      var ns = /^\*\s+as\s+([A-Za-z_][A-Za-z0-9_]*)/.exec(clause);
      if (!ns) throw etaEsmError(holder.path, "unsupported namespace import: " + clause);
      lines.push("var " + ns[1] + " = " + varName + ";");
    } else if (clause.charAt(0) === "{") {
      etaNamedImports(clause, sub, lines);
    } else {
      var comma = clause.indexOf(",");
      var defaultName = (comma >= 0 ? clause.slice(0, comma) : clause).trim();
      if (!etaValidIdentifier(defaultName)) throw etaEsmError(holder.path, "invalid default import: " + defaultName);
      lines.push("var " + defaultName + " = __etaDefault(" + varName + ");");
      if (comma >= 0) {
        var rest = clause.slice(comma + 1).trim();
        if (rest.charAt(0) === "{") etaNamedImports(rest, sub, lines);
        else {
          var ns2 = /^\*\s+as\s+([A-Za-z_][A-Za-z0-9_]*)/.exec(rest);
          if (!ns2) throw etaEsmError(holder.path, "unsupported import clause: " + clause);
          lines.push("var " + ns2[1] + " = " + varName + ";");
        }
      }
    }
    holder.counter = sub.counter;
    return lines.join("\n");
  }
  function etaExportFromList(clause, request, holder) {
    var match = /^\{([\s\S]*?)\}\s*from\s+(['"])([^'"]+)\2/.exec(clause);
    if (!match) return null;
    var varName = "__etaRe" + (holder.counter++);
    var lines = ["var " + varName + " = require(" + JSON.stringify(match[3]) + ");"];
    var items = etaSplitTopLevel(match[1], ",");
    for (var i = 0; i < items.length; i++) {
      var item = items[i].trim();
      if (!item) continue;
      var asIndex = item.indexOf(" as ");
      var orig = (asIndex >= 0 ? item.slice(0, asIndex) : item).trim();
      var alias = (asIndex >= 0 ? item.slice(asIndex + 4) : item).trim();
      if (!etaValidIdentifier(orig) || !etaValidIdentifier(alias)) throw etaEsmError(holder.path, "invalid re-export: " + item);
      lines.push("exports[" + JSON.stringify(alias) + "] = " + varName + "[" + JSON.stringify(orig) + "];");
    }
    return lines.join("\n");
  }
  function etaExportStatement(stmt, holder) {
    var text = stmt.trim();
    if (text.lastIndexOf("export default", 0) === 0) {
      var body = text.slice("export default".length).trim();
      if (body.charAt(body.length - 1) === ";") body = body.slice(0, -1).trim();
      var declPrefix = "";
      var rest = body;
      var asyncPrefix = false;
      if (rest.indexOf("async ") === 0) { asyncPrefix = true; rest = rest.slice(6).trim(); }
      if (rest.indexOf("function") === 0 || rest.indexOf("class") === 0) {
        var kind = rest.indexOf("function") === 0 ? "function" : "class";
        var nameMatch = /^(?:function\s*\*?|class)\s+([A-Za-z_][A-Za-z0-9_]*)/.exec(rest);
        var decl = (asyncPrefix ? "async " : "") + body;
        if (nameMatch) {
          return "var __etaDef" + (holder.counter++) + ";\n" + decl + "\nexports[\"default\"] = " + nameMatch[1] + ";";
        }
        return "exports[\"default\"] = " + decl + ";";
      }
      return "exports[\"default\"] = (" + body + ");";
    }
    if (text.indexOf("export function") === 0 || text.indexOf("export async function") === 0 || text.indexOf("export class") === 0) {
      var declaration = text.slice("export ".length).trim();
      var dname = /(?:function\s*\*?|class)\s+([A-Za-z_][A-Za-z0-9_]*)/.exec(declaration);
      if (!dname) throw etaEsmError(holder.path, "unsupported exported declaration");
      return declaration + "\nexports[" + JSON.stringify(dname[1]) + "] = " + dname[1] + ";";
    }
    if (text.indexOf("export const ") === 0 || text.indexOf("export let ") === 0 || text.indexOf("export var ") === 0) {
      var statement = text.slice("export ".length).trim();
      var declarationText = statement.charAt(statement.length - 1) === ";" ? statement.slice(0, -1) : statement;
      var keyword = declarationText.split(/\s+/)[0];
      var restDecl = declarationText.slice(keyword.length).trim();
      var declarators = etaSplitTopLevel(restDecl, ",");
      var lines = [declarationText + ";"];
      for (var i = 0; i < declarators.length; i++) {
        var item = declarators[i].trim();
        if (!item) continue;
        var eq = item.indexOf("=");
        var name = (eq >= 0 ? item.slice(0, eq) : item).trim();
        if (!etaValidIdentifier(name)) throw etaEsmError(holder.path, "unsupported export declaration: " + item.slice(0, 40));
        lines.push("exports[" + JSON.stringify(name) + "] = " + name + ";");
      }
      return lines.join("\n");
    }
    if (text.indexOf("export *") === 0) {
      var starAs = /^export\s*\*\s+as\s+([A-Za-z_][A-Za-z0-9_]*)\s+from\s+(['"])([^'"]+)\2/.exec(text);
      if (starAs) return "exports[" + JSON.stringify(starAs[1]) + "] = require(" + JSON.stringify(starAs[3]) + ");";
      var star = /^export\s*\*\s+from\s+(['"])([^'"]+)\1/.exec(text);
      if (!star) throw etaEsmError(holder.path, "unsupported export star: " + text.slice(0, 60));
      return "__etaExportStar(exports, require(" + JSON.stringify(star[2]) + "));";
    }
    if (text.indexOf("export {") === 0) {
      var fromClause = etaExportFromList(text.slice("export".length).trim(), null, holder);
      if (fromClause) return fromClause;
      var local = /^\{([\s\S]*?)\}/.exec(text.slice("export".length).trim());
      if (!local) throw etaEsmError(holder.path, "unsupported export list");
      var items = etaSplitTopLevel(local[1], ",");
      var lines2 = [];
      for (var j = 0; j < items.length; j++) {
        var entry = items[j].trim();
        if (!entry) continue;
        var asIdx = entry.indexOf(" as ");
        var localName = (asIdx >= 0 ? entry.slice(0, asIdx) : entry).trim();
        var exportName = (asIdx >= 0 ? entry.slice(asIdx + 4) : entry).trim();
        if (!etaValidIdentifier(localName) || !etaValidIdentifier(exportName)) throw etaEsmError(holder.path, "invalid export list item: " + entry);
        lines2.push("exports[" + JSON.stringify(exportName) + "] = " + localName + ";");
      }
      return lines2.join("\n");
    }
    throw etaEsmError(holder.path, "unsupported export statement: " + text.slice(0, 80));
  }
  function etaCheckDynamicImport(source, path) {
    var i = 0;
    var len = source.length;
    while (i < len) {
      var ch = source.charAt(i);
      if (ch === "'" || ch === "\"") { i = etaSkipString(source, i); continue; }
      if (ch === "`") { i = etaSkipTemplate(source, i); continue; }
      if (ch === "/" && (source.charAt(i + 1) === "/" || source.charAt(i + 1) === "*")) { i = etaSkipComment(source, i); continue; }
      if (ch === "i" && source.slice(i, i + 6) === "import" && !/[A-Za-z0-9_]/.test(source.charAt(i + 6)) &&
          (i === 0 || !/[A-Za-z0-9_.]/.test(source.charAt(i - 1)))) {
        var probe = i + 6;
        while (probe < len && /\s/.test(source.charAt(probe))) probe++;
        var next = source.charAt(probe);
        if (next === "(" || next === ".") {
          throw etaEsmError(path, "dynamic import() and import.meta are not supported by the synchronous V8 loader");
        }
      }
      i++;
    }
  }
  function etaTransformEsm(source, path) {
    etaCheckDynamicImport(source, path);
    var len = source.length;
    var out = [];
    var cursor = 0;
    var i = 0;
    var brace = 0, paren = 0, bracket = 0;
    var holder = { path: path, counter: 0, varName: "" };
    while (i < len) {
      var ch = source.charAt(i);
      if (ch === "'" || ch === "\"") { i = etaSkipString(source, i); continue; }
      if (ch === "`") { i = etaSkipTemplate(source, i); continue; }
      if (ch === "/" && (source.charAt(i + 1) === "/" || source.charAt(i + 1) === "*")) { i = etaSkipComment(source, i); continue; }
      if (ch === "{") { brace++; i++; continue; }
      if (ch === "}") { brace--; i++; continue; }
      if (ch === "(") { paren++; i++; continue; }
      if (ch === ")") { paren--; i++; continue; }
      if (ch === "[") { bracket++; i++; continue; }
      if (ch === "]") { bracket--; i++; continue; }
      if (ch === "i" && source.slice(i, i + 6) === "import" && !/[A-Za-z0-9_]/.test(source.charAt(i + 6)) &&
          source.charAt(i - 1) !== ".") {
        var dynProbe = i + 6;
        while (dynProbe < len && /\s/.test(source.charAt(dynProbe))) dynProbe++;
        var dynNext = source.charAt(dynProbe);
        if (dynNext === "(" || dynNext === ".") {
          throw etaEsmError(path, "dynamic import() and import.meta are not supported by the synchronous V8 loader");
        }
      }
      if (brace === 0 && paren === 0 && bracket === 0 &&
          (ch === "i" || ch === "e") && (i === 0 || /\s|;|\n/.test(source.charAt(i - 1)))) {
        var lineStart = true;
        for (var j = i - 1; j >= 0; j--) {
          var prev = source.charAt(j);
          if (prev === " " || prev === "\t" || prev === "\r") continue;
          lineStart = prev === "\n" || prev === ";";
          break;
        }
        if (lineStart && source.slice(i, i + 6) === "import" && !/[A-Za-z0-9_]/.test(source.charAt(i + 6))) {
          var nextChar = source.charAt(i + 6);
          if (nextChar === "(" || nextChar === ".") { i += 6; continue; }
          var impEnd = etaScanStatementEnd(source, i, true);
          var impText = source.slice(i, impEnd);
          out.push(source.slice(cursor, i));
          out.push(etaImportStatement(impText, holder));
          cursor = impEnd;
          i = impEnd;
          continue;
        }
        if (lineStart && source.slice(i, i + 6) === "export" && !/[A-Za-z0-9_]/.test(source.charAt(i + 6))) {
          var expEnd;
          var probe = i + 6;
          while (probe < len && (source.charAt(probe) === " " || source.charAt(probe) === "\t")) probe++;
          var after = source.slice(probe, probe + 40);
          if (after.indexOf("function") === 0 || after.indexOf("async function") === 0 || after.indexOf("class") === 0) {
            expEnd = etaScanDeclarationEnd(source, probe);
          } else {
            var defaultProbe = after.indexOf("default") === 0 ? after.slice(7).trim() : null;
            if (defaultProbe !== null && (defaultProbe.indexOf("function") === 0 || defaultProbe.indexOf("async function") === 0 || defaultProbe.indexOf("class") === 0)) {
              expEnd = etaScanDeclarationEnd(source, probe);
            } else {
              expEnd = etaScanStatementEnd(source, i, true);
            }
          }
          var expText = source.slice(i, expEnd);
          out.push(source.slice(cursor, i));
          out.push(etaExportStatement(expText, holder));
          cursor = expEnd;
          i = expEnd;
          continue;
        }
      }
      i++;
    }
    out.push(source.slice(cursor));
    return "\"use strict\";\nObject.defineProperty(exports, \"__esModule\", { value: true });\n" + out.join("");
  }
  function isEsmModulePath(path) {
    if (path.slice(-4) === ".mjs") return true;
    if (path.slice(-3) !== ".js") return false;
    var dir = dirnameOf(path);
    while (true) {
      var packagePath = dir ? dir + "/package.json" : "package.json";
      if (hasModuleSource(packagePath)) {
        try {
          var pkg = JSON.parse(moduleSources[packagePath]);
          return !!(pkg && pkg.type === "module");
        } catch (e) {
          return false;
        }
      }
      if (!dir) break;
      var parent = dirnameOf(dir);
      if (parent === dir) break;
      dir = parent;
    }
    return false;
  }
  function loadModule(path) {
    if (moduleCache[path]) return moduleCache[path].exports;
    var source = moduleSources[path];
    var module = { id: path, filename: path, exports: {}, loaded: false, children: [], paths: [] };
    moduleCache[path] = module;
    try {
      if (path.slice(-5) === ".json") {
        module.exports = JSON.parse(String(source));
      } else {
        var localRequire = createRequire(path);
        var dir = dirnameOf(path);
        var moduleCode = String(source);
        if (isEsmModulePath(path)) moduleCode = etaTransformEsm(moduleCode, path) + "\n//# sourceURL=" + path;
        else moduleCode = moduleCode + "\n//# sourceURL=" + path;
        try {
          var fn = new Function("exports", "require", "module", "__filename", "__dirname", moduleCode);
          fn.call(module.exports, module.exports, localRequire, module, path, dir || ".");
        } catch (moduleError) {
          if (moduleError && typeof moduleError.message === "string" && moduleError.message.indexOf("[" + path + "]") < 0) {
            moduleError.message = "[" + path + "] " + moduleError.message;
          }
          throw moduleError;
        }
      }
      module.loaded = true;
      return module.exports;
    } catch (error) {
      delete moduleCache[path];
      throw error;
    }
  }
  function createRequire(fromPath) {
    var basePath = normalizeModulePath(fromPath || "__entry__.js");
    function localRequire(id) {
      if (typeof id !== "string" || !id) throw new TypeError("require() id must be a non-empty string");
      var name = id.indexOf("node:") === 0 ? id.slice(5) : id;
      if (hasOwn(builtins, name)) return builtins[name];
      if (name === "fs" || name === "fs/promises" || name === "child_process" || name === "net" || name === "http" ||
          name === "https" || name === "http2" || name === "tls" || name === "dgram" || name === "cluster" ||
          name === "worker_threads" || name === "crypto" || name === "zlib" || name === "vm") {
        throw unsupported("require('" + name + "')",
          "Eta V8 Node-compat exposes sync builtin shims only; use hostCall with granted capabilities for network/storage");
      }
      var resolved = resolveModuleId(name, basePath);
      if (resolved) return loadModule(resolved);
      var relative = name === "." || name === ".." || name.charAt(0) === "/" ||
        name.indexOf("./") === 0 || name.indexOf("../") === 0;
      var error = new Error("MODULE_NOT_FOUND: Cannot find module '" + id + "' from '" + basePath + "'." +
        (relative ? " Add package files under a declared v8ModuleRoots directory (lib, modules, or node_modules)." :
          " Install the pure-JS package under node_modules and declare v8ModuleRoots; supported builtins: " +
            Object.keys(builtins).join(", ")));
      error.code = "MODULE_NOT_FOUND";
      throw error;
    }
    localRequire.resolve = function (id) {
      var name = String(id || "").replace(/^node:/, "");
      if (hasOwn(builtins, name)) return name;
      var resolved = resolveModuleId(name, basePath);
      if (resolved) return resolved;
      var error = new Error("MODULE_NOT_FOUND: Cannot resolve module '" + id + "' from '" + basePath + "'");
      error.code = "MODULE_NOT_FOUND";
      throw error;
    };
    localRequire.cache = moduleCache;
    localRequire.builtinModules = Object.keys(builtins);
    localRequire.main = mainModule;
    return localRequire;
  }
  root.__etaSetModules = function (map) {
    for (var key in moduleSources) {
      if (hasOwn(moduleSources, key)) delete moduleSources[key];
    }
    for (var cacheKey in moduleCache) {
      if (hasOwn(moduleCache, cacheKey)) delete moduleCache[cacheKey];
    }
    if (map && typeof map === "object") {
      var keys = Object.keys(map);
      for (var i = 0; i < keys.length; i++) {
        if (typeof map[keys[i]] === "string") moduleSources[normalizeModulePath(keys[i])] = map[keys[i]];
      }
    }
  };
  function __etaDefault(mod) {
    return mod && mod.__esModule ? mod["default"] : mod;
  }
  function __etaExportStar(target, source) {
    if (!source) return;
    var keys = Object.keys(source);
    for (var i = 0; i < keys.length; i++) {
      var key = keys[i];
      if (key !== "default" && key !== "__esModule" && !hasOwn(target, key)) target[key] = source[key];
    }
  }
  root.__etaTransformEsm = etaTransformEsm;
  root.__etaDefault = __etaDefault;
  root.__etaExportStar = __etaExportStar;
  root.require = createRequire("__entry__.js");
  moduleModule.require = root.require;
  moduleModule.createRequire = function (filename) { return createRequire(filename || "__entry__.js"); };

  if (typeof root.TextEncoder === "undefined") {
    root.TextEncoder = function TextEncoder() {};
    root.TextEncoder.prototype.encode = function (text) { return Buffer.from(String(text), "utf8"); };
  }
  if (typeof root.TextDecoder === "undefined") {
    root.TextDecoder = function TextDecoder(encoding) { this.encoding = normalizeEncoding(encoding); };
    root.TextDecoder.prototype.decode = function (value) {
      if (value === undefined || value === null) return "";
      if (value instanceof ArrayBuffer) value = new Uint8Array(value);
      return Buffer.from(value).toString(this.encoding);
    };
  }
  if (typeof root.btoa === "undefined") {
    root.btoa = function (text) { return Buffer.from(String(text), "latin1").toString("base64"); };
  }
  if (typeof root.atob === "undefined") {
    root.atob = function (text) { return Buffer.from(String(text), "base64").toString("latin1"); };
  }
  if (typeof root.console === "undefined") {
    root.console = {
      log: function () {}, info: function () {}, warn: function () {}, error: function () {}, debug: function () {},
      dir: function () {}, trace: function () {}, time: function () {}, timeEnd: function () {}
    };
  }
  if (typeof root.URL === "undefined") root.URL = EtaURL;
  if (typeof root.URLSearchParams === "undefined") root.URLSearchParams = URLSearchParams;

  root.process = process;
  root.Buffer = Buffer;
  root.Headers = EtaHeaders;
  root.Response = EtaResponse;
  root.Request = EtaRequest;
  root.AbortController = AbortController;
  root.AbortSignal = AbortSignal;
  root.fetch = fetch;
  root.setTimeout = setTimeout;
  root.clearTimeout = clearTimeout;
  root.setInterval = setInterval;
  root.clearInterval = clearInterval;
  root.setImmediate = setImmediate;
  root.clearImmediate = clearImmediate;
  root.queueMicrotask = queueMicrotask;
  root.__etaFinish = __etaFinish;
  root.__etaAsyncStep = __etaAsyncStep;
  root.__etaAsyncReset = __etaAsyncReset;
  root.__etaNodeCompat = { version: "0.5.0", builtins: Object.keys(builtins), syncOnly: false, esm: true, asyncPump: true, fetch: true };
})(typeof globalThis !== "undefined" ? globalThis : this);
"""

    fun wrapScript(script: String): String = buildString {
        append("(function(){")
        append("var module={exports:{}};")
        append("var exports=module.exports;")
        append("var __filename='__entry__.js';")
        append("var __dirname='.';")
        append("var __etaInitialExports=module.exports;")
        append("var __etaResult=eval(").append(JSONObject.quote(script)).append(");")
        append("var __etaHasExports=module.exports!==__etaInitialExports||")
        append("(module.exports&&typeof module.exports==='object'&&Object.keys(module.exports).length>0);")
        append("if(__etaHasExports)__etaResult=module.exports;")
        append("if(typeof __etaResult==='function')__etaResult=__etaResult(typeof args==='undefined'?{}:args);")
        append("return __etaFinish(__etaResult);")
        append("})()")
    }
}
