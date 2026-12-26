/*
 * Winlator HTML5 runtime shim.
 * Gives games written for NW.js the desktop pieces they expect (require, fs,
 * path, os, process, Buffer, nw). File access goes through WinlatorFS, which
 * only reaches the game's own folder: "/" is the game folder.
 */
(function () {
    "use strict";
    if (window.__winlatorShim) return;
    window.__winlatorShim = true;

    var bridge = window.WinlatorFS;

    // the app gives TyranoScript a Windows user agent (Html5GameActivity);
    // newer versions also take Chrome on a Linux platform for Android
    if (/Windows NT/.test(navigator.userAgent)) {
        try { Object.defineProperty(navigator, "platform", {configurable: true, get: function () { return "Win32"; }}); }
        catch (e) {}
    }

    // RPG Maker MV/MZ read pixels back from 2D canvases often (text/tone/bitmaps);
    // default willReadFrequently:true to avoid slow GPU readbacks and console spam.
    if (window.HTMLCanvasElement && HTMLCanvasElement.prototype.getContext) {
        var origGetContext = HTMLCanvasElement.prototype.getContext;
        HTMLCanvasElement.prototype.getContext = function (type, options) {
            if (type === "2d") {
                if (options == null) options = {willReadFrequently: true};
                else if (typeof options === "object" && !("willReadFrequently" in options)) {
                    options = Object.assign({willReadFrequently: true}, options);
                }
            }
            return origGetContext.call(this, type, options);
        };
    }

    // NW.js's Chrome turned NaN pixel coordinates into 0; current Chromium
    // enforces the range and throws "Value is not of type 'long'". RPG Maker
    // plugins that ask for textColor(undefined) hit this on start.
    if (window.CanvasRenderingContext2D) {
        var finite = function (args) {
            for (var i = 0; i < args.length; i++) {
                if (typeof args[i] === "number" && !isFinite(args[i])) args[i] = 0;
            }
            return args;
        };
        ["getImageData", "putImageData"].forEach(function (name) {
            var orig = CanvasRenderingContext2D.prototype[name];
            if (typeof orig !== "function") return;
            CanvasRenderingContext2D.prototype[name] = function () {
                return orig.apply(this, finite(Array.prototype.slice.call(arguments)));
            };
        });
    }

    // Older RPG Maker MV calls preventDefault() in document/window touch listeners
    // registered with boolean useCapture; Chromium defaults those to passive:true.
    // Also map deprecated "unload" listeners to "pagehide" to avoid Permissions-Policy errors.
    if (window.EventTarget && EventTarget.prototype.addEventListener) {
        var origAddEventListener = EventTarget.prototype.addEventListener;
        EventTarget.prototype.addEventListener = function (type, listener, options) {
            if (type === "unload") {
                type = "pagehide";
            }
            if ((type === "touchstart" || type === "touchmove") &&
                (this === window || this === document || this === document.documentElement || this === document.body) &&
                (options === undefined || typeof options === "boolean")) {
                options = {capture: !!options, passive: false};
            }
            // NW.js gives a window error listener added while the page is
            // still loading only a muted "Script error." (error null), so
            // RPG Maker MZ starts even when a plugin throws at load time.
            if (type === "error" && this === window && typeof listener === "function" &&
                document.readyState !== "complete" && !listener.__winlatorRawError) {
                var inner = listener;
                listener = mutedErrorListeners.get(inner);
                if (!listener) {
                    listener = function (e) {
                        if (e instanceof ErrorEvent && e.error) {
                            e = new ErrorEvent("error", {message: "Script error.", filename: "", lineno: 0, colno: 0, error: null});
                        }
                        return inner.call(this, e);
                    };
                    mutedErrorListeners.set(inner, listener);
                }
            }
            return origAddEventListener.call(this, type, listener, options);
        };
        var mutedErrorListeners = new WeakMap();
        var origRemoveEventListener = EventTarget.prototype.removeEventListener;
        EventTarget.prototype.removeEventListener = function (type, listener, options) {
            if (type === "error" && this === window && mutedErrorListeners.has(listener)) {
                listener = mutedErrorListeners.get(listener);
            }
            return origRemoveEventListener.call(this, type, listener, options);
        };
    }

    // Limit PIXI.Loader concurrency on mobile WebView so plugins that preload many
    // large animated GIF/APNG assets at boot (e.g. ApngPicture) don't spike memory all at once.
    window.addEventListener("load", function () {
        try {
            if (window.PIXI && PIXI.Loader && PIXI.Loader.shared && PIXI.Loader.shared.concurrency > 2) {
                PIXI.Loader.shared.concurrency = 2;
            }
        }
        catch (e) {}
    });
    // The WebView's own message for an uncaught error has no stack, and
    // errors from eval or new Function code point at the page: log the stack.
    (function () {
        var logged = 0;
        function logStack(kind, err) {
            if (!err || !err.stack || logged >= 20) return;
            logged++;
            console.log("Winlator " + kind + " stack: " + String(err.stack).slice(0, 2000));
        }
        var onError = function (e) { logStack("error", e.error); };
        onError.__winlatorRawError = true;
        window.addEventListener("error", onError, true);
        window.addEventListener("unhandledrejection", function (e) { logStack("rejection", e.reason); });
    })();
    // RPG Maker MoviePicture: an "outer" movie is joined to the save folder's
    // parent into a full path; on Windows its drive letter tells the plugin to
    // use it as is. Our full paths start with "/" instead, so without this the
    // folder and extension were added a second time.
    window.addEventListener("load", function () {
        var im = window.ImageManager;
        if (!im || typeof im.getVideoFilePath !== "function" || im.getVideoFilePath.__winlator) return;
        var orig = im.getVideoFilePath;
        var patched = function (filename) {
            if (typeof filename === "string" && filename.charAt(0) === "/") {
                return encodeURI(filename);
            }
            return orig.apply(this, arguments);
        };
        patched.__winlator = true;
        im.getVideoFilePath = patched;
    });
    // RPG Maker MV: a preload plugin made for cores before 1.3 sets
    // ImageManager._imageCache = {} (its own url -> image map). Cores from
    // 1.3 on keep an ImageCache there and call get/add on it, so the game
    // stopped at boot. Use a real ImageCache that also holds the plugin's
    // url entries (ImageCache keeps its own in _items), and give the
    // plugin the old _cache it walks when purging.
    window.addEventListener("load", function () {
        var im = window.ImageManager, IC = window.ImageCache;
        if (!im || typeof IC !== "function") return;
        var cache = im._imageCache;
        if (!cache || typeof cache !== "object" || typeof cache.get === "function") return;
        var merged = new IC();
        Object.keys(cache).forEach(function (key) { merged[key] = cache[key]; });
        im._imageCache = merged;
        if (im._cache === undefined) im._cache = {};
        console.log("Winlator: ImageManager._imageCache was replaced by a plugin for older RPG Maker cores; kept both");
    });
    // The same old-core plugins wrap Bitmap._onLoad and read
    // this._image.width after the core's _onLoad ran. Community cores
    // (1.3+) already let go of the image there when it only had to be
    // requested (_clearImgInstance -> _image = null), so every reserved
    // picture threw. Let go of it right after the plugin's code instead.
    window.addEventListener("load", function () {
        var B = window.Bitmap;
        if (!B || !B.prototype || typeof B.prototype._clearImgInstance !== "function") return;
        var onLoad = B.prototype._onLoad;
        if (typeof onLoad !== "function" || !/this\._image\.(width|height)/.test(String(onLoad))) return;
        B.prototype._onLoad = function () {
            var proto = B.prototype, clear = proto._clearImgInstance, pending = [];
            proto._clearImgInstance = function () { pending.push(this); };
            try {
                return onLoad.apply(this, arguments);
            } finally {
                proto._clearImgInstance = clear;
                pending.forEach(function (bitmap) {
                    if (bitmap._image) clear.call(bitmap);
                });
            }
        };
        console.log("Winlator: a plugin reads Bitmap._image after the core let go of it; image kept until the plugin is done");
    });
    // RPG Maker: a plugin file renamed with a prefix (villaA_Foo.js) is
    // registered under the new name, while the plugin still asks for the
    // settings of its own name (Foo). Fall back to "<prefix>_Foo" then.
    // plugins.js assigns $plugins right after the engine scripts loaded.
    (function () {
        var plugins, noted = {};
        function patchParameters() {
            var pm = window.PluginManager;
            if (!pm || typeof pm.parameters !== "function" || pm.parameters.__winlator) return;
            var orig = pm.parameters;
            var patched = function (name) {
                var res = orig.apply(this, arguments);
                if (res && Object.keys(res).length) return res;
                var key = String(name).toLowerCase(), all = pm._parameters || {};
                for (var k in all) {
                    if (k.length > key.length + 1 && k.slice(-key.length) === key &&
                        /[_\-]/.test(k.charAt(k.length - key.length - 1))) {
                        if (!noted[key]) console.log("Winlator: plugin " + name + " uses the settings of " + k);
                        noted[key] = true;
                        return all[k];
                    }
                }
                return res;
            };
            patched.__winlator = true;
            pm.parameters = patched;
        }
        try {
            Object.defineProperty(window, "$plugins", {
                configurable: true,
                enumerable: true,
                get: function () { return plugins; },
                set: function (v) { plugins = v; try { patchParameters(); } catch (e) {} }
            });
        } catch (e) {}
    })();
    var entryPath = decodeURIComponent(location.pathname);
    // Electron game: the server names its main script in our url
    // a plain web page (node=0) has no Node.js either
    var electronMain = null, withNode = true;
    try {
        var shimSrc = document.currentScript ? document.currentScript.src : "";
        var shimMatch = /[?&]electron=([^&]*)/.exec(shimSrc);
        if (shimMatch) electronMain = decodeURIComponent(shimMatch[1]);
        if (electronMain || /[?&]node=0(&|$)/.test(shimSrc)) withNode = false;
    }
    catch (e) {}
    // NW.js reads game files from disk: a request for a missing file fails
    // (error event, status 0) instead of loading a 404 page. RPG Maker MV's
    // image decrypter only handles the failure; after a 404 load it left the
    // picture loading forever. Plain web pages keep the 404.
    if (window.XMLHttpRequest && !/[?&]node=0(&|$)/.test(shimSrc || "")) {
        (function () {
            var OrigXHR = window.XMLHttpRequest;
            var WinlatorXHR = function () {
                var xhr = new OrigXHR();
                xhr.addEventListener("load", function (e) {
                    if (xhr.status !== 404) return;
                    try { if (new URL(xhr.responseURL || location.href).origin !== location.origin) return; }
                    catch (err) { return; }
                    e.stopImmediatePropagation();
                    Object.defineProperty(xhr, "status", {configurable: true, get: function () { return 0; }});
                    xhr.dispatchEvent(new ProgressEvent("error"));
                });
                return xhr;
            };
            WinlatorXHR.prototype = OrigXHR.prototype;
            ["UNSENT", "OPENED", "HEADERS_RECEIVED", "LOADING", "DONE"].forEach(function (k) { WinlatorXHR[k] = OrigXHR[k]; });
            window.XMLHttpRequest = WinlatorXHR;
        })();
    }
    var noop = function () {};

    /* ---------- Buffer (just enough for fs) ---------- */

    function bytesToBase64(bytes) {
        var chunks = [];
        for (var i = 0; i < bytes.length; i += 0x8000) {
            chunks.push(String.fromCharCode.apply(null, bytes.subarray(i, i + 0x8000)));
        }
        return btoa(chunks.join(""));
    }

    function base64ToBytes(text) {
        var binary = atob(text);
        var bytes = new Uint8Array(binary.length);
        for (var i = 0; i < binary.length; i++) bytes[i] = binary.charCodeAt(i);
        return bytes;
    }

    class Buffer extends Uint8Array {
        // old Node code still writes new Buffer(text, "base64") and new
        // Buffer([1, 2]); a plain Uint8Array would make an empty buffer of the text
        constructor(value, encodingOrOffset, length) {
            if (typeof value === "string") {
                var bytes = Buffer.from(value, encodingOrOffset);
                super(bytes.buffer, bytes.byteOffset, bytes.byteLength);
            }
            else if (value instanceof ArrayBuffer || (typeof SharedArrayBuffer !== "undefined" && value instanceof SharedArrayBuffer)) {
                super(value, encodingOrOffset || 0, length === undefined ? value.byteLength - (encodingOrOffset || 0) : length);
            }
            else super(value === undefined ? 0 : value);
        }
        static from(value, encoding) {
            if (typeof value === "string") {
                if (encoding === "base64") return Buffer._wrap(base64ToBytes(value));
                if (encoding === "hex") {
                    var hex = new Uint8Array(value.length >> 1);
                    for (var i = 0; i < hex.length; i++) hex[i] = parseInt(value.substr(i * 2, 2), 16);
                    return Buffer._wrap(hex);
                }
                if (encoding === "latin1" || encoding === "binary") {
                    var latin = new Uint8Array(value.length);
                    for (var j = 0; j < value.length; j++) latin[j] = value.charCodeAt(j) & 0xff;
                    return Buffer._wrap(latin);
                }
                return Buffer._wrap(new TextEncoder().encode(value));
            }
            if (value instanceof ArrayBuffer) return Buffer._wrap(new Uint8Array(value));
            if (ArrayBuffer.isView(value)) return Buffer._wrap(new Uint8Array(value.buffer, value.byteOffset, value.byteLength).slice());
            if (Array.isArray(value)) return Buffer._wrap(Uint8Array.from(value));
            throw new TypeError("Buffer.from: unsupported value");
        }
        static _wrap(bytes) {
            return new Buffer(bytes.buffer, bytes.byteOffset, bytes.byteLength);
        }
        static alloc(size, fill) {
            var buffer = new Buffer(size);
            if (fill !== undefined) buffer.fill(typeof fill === "string" ? fill.charCodeAt(0) : fill);
            return buffer;
        }
        static allocUnsafe(size) { return new Buffer(size); }
        static isBuffer(value) { return value instanceof Buffer; }
        static byteLength(value, encoding) {
            return typeof value === "string" ? Buffer.from(value, encoding).length : value.byteLength;
        }
        static concat(list, total) {
            if (total === undefined) total = list.reduce(function (n, b) { return n + b.length; }, 0);
            var result = new Buffer(total), offset = 0;
            list.forEach(function (b) { result.set(b.subarray(0, total - offset), offset); offset += b.length; });
            return result;
        }
        toString(encoding, start, end) {
            var bytes = this.subarray(start || 0, end === undefined ? this.length : end);
            if (encoding === "base64") return bytesToBase64(bytes);
            if (encoding === "hex") return Array.prototype.map.call(bytes, function (b) { return (b < 16 ? "0" : "") + b.toString(16); }).join("");
            if (encoding === "latin1" || encoding === "binary" || encoding === "ascii") {
                var s = "";
                for (var i = 0; i < bytes.length; i++) s += String.fromCharCode(bytes[i]);
                return s;
            }
            return new TextDecoder("utf-8").decode(bytes);
        }
        toJSON() { return {type: "Buffer", data: Array.from(this)}; }
        equals(other) {
            if (this.length !== other.length) return false;
            for (var i = 0; i < this.length; i++) if (this[i] !== other[i]) return false;
            return true;
        }
        slice(start, end) { return Buffer._wrap(this.subarray(start, end)); }
    }

    // Node's number readers and writers (readUInt32LE, writeInt16BE...), and
    // their lowercase "Uint" names; games read their own pack file headers
    (function () {
        var types = [["UInt8", 1, "Uint8"], ["Int8", 1, "Int8"], ["UInt16", 2, "Uint16"], ["Int16", 2, "Int16"],
                     ["UInt32", 4, "Uint32"], ["Int32", 4, "Int32"], ["Float", 4, "Float32"], ["Double", 8, "Float64"],
                     ["BigUInt64", 8, "BigUint64"], ["BigInt64", 8, "BigInt64"]];
        function view(buffer) { return new DataView(buffer.buffer, buffer.byteOffset, buffer.byteLength); }
        function check(buffer, offset, size) {
            offset = offset === undefined ? 0 : offset;
            if (offset < 0 || offset + size > buffer.length || offset !== Math.floor(offset)) {
                var error = new RangeError("The value of \"offset\" is out of range. It must be >= 0 and <= " + (buffer.length - size) + ". Received " + offset);
                error.code = "ERR_OUT_OF_RANGE";
                throw error;
            }
            return offset;
        }
        types.forEach(function (type) {
            var name = type[0], size = type[1], get = "get" + type[2], set = "set" + type[2];
            var endings = size === 1 ? [""] : ["LE", "BE"];
            endings.forEach(function (end) {
                var little = end === "LE";
                var read = function (offset) { offset = check(this, offset, size); return view(this)[get](offset, little); };
                var write = function (value, offset) { offset = check(this, offset, size); view(this)[set](offset, value, little); return offset + size; };
                [name, name.replace("UInt", "Uint")].forEach(function (n) {
                    if (!Buffer.prototype["read" + n + end]) Buffer.prototype["read" + n + end] = read;
                    if (!Buffer.prototype["write" + n + end]) Buffer.prototype["write" + n + end] = write;
                });
            });
        });
    })();

    /* ---------- crypto (AES-GCM / AES-CTR decipher and cipher, random bytes) ----------
     * Synchronous like Node's: WebCrypto only offers promises. Some games keep their
     * plugins sealed with aes-256-gcm and open them at start through createDecipheriv. */

    var aesSbox = null, aesTe = null, aesKeyCache = null;

    function aesSetup() {
        if (aesSbox) return;
        function gmul(a, b) {
            var p = 0;
            for (var i = 0; i < 8; i++) {
                if (b & 1) p ^= a;
                var hi = a & 0x80;
                a = (a << 1) & 0xff;
                if (hi) a ^= 0x1b;
                b >>= 1;
            }
            return p;
        }
        aesSbox = new Uint8Array(256);
        for (var x = 0; x < 256; x++) {
            var inv = 0;
            if (x) for (var y = 1; y < 256; y++) if (gmul(x, y) === 1) { inv = y; break; }
            var s = inv, r = inv;
            for (var k = 0; k < 4; k++) { r = ((r << 1) | (r >> 7)) & 0xff; s ^= r; }
            aesSbox[x] = s ^ 0x63;
        }
        aesTe = [new Uint32Array(256), new Uint32Array(256), new Uint32Array(256), new Uint32Array(256)];
        for (var i = 0; i < 256; i++) {
            var v = aesSbox[i];
            var w = ((gmul(v, 2) << 24) | (v << 16) | (v << 8) | gmul(v, 3)) >>> 0;
            for (var t = 0; t < 4; t++) {
                aesTe[t][i] = w;
                w = ((w >>> 8) | (w << 24)) >>> 0;
            }
        }
    }

    function aesExpandKey(key) {
        aesSetup();
        var nk = key.length >> 2;
        if ((nk !== 4 && nk !== 6 && nk !== 8) || key.length % 4) throw new Error("Invalid key length");
        var rounds = nk + 6, total = 4 * (rounds + 1);
        var w = new Uint32Array(total), rcon = 1;
        for (var i = 0; i < nk; i++) w[i] = ((key[4 * i] << 24) | (key[4 * i + 1] << 16) | (key[4 * i + 2] << 8) | key[4 * i + 3]) >>> 0;
        for (i = nk; i < total; i++) {
            var t = w[i - 1];
            if (i % nk === 0) {
                t = ((t << 8) | (t >>> 24)) >>> 0;
                t = ((aesSbox[t >>> 24] << 24) | (aesSbox[(t >>> 16) & 255] << 16) | (aesSbox[(t >>> 8) & 255] << 8) | aesSbox[t & 255]) >>> 0;
                t = (t ^ (rcon << 24)) >>> 0;
                rcon = ((rcon << 1) ^ ((rcon & 0x80) ? 0x1b : 0)) & 0xff;
            }
            else if (nk > 6 && i % nk === 4) {
                t = ((aesSbox[t >>> 24] << 24) | (aesSbox[(t >>> 16) & 255] << 16) | (aesSbox[(t >>> 8) & 255] << 8) | aesSbox[t & 255]) >>> 0;
            }
            w[i] = (w[i - nk] ^ t) >>> 0;
        }
        return {w: w, rounds: rounds};
    }

    /* encrypts one block given as 4 big-endian words; returns 4 words */
    function aesEncryptBlock(ks, s0, s1, s2, s3) {
        var w = ks.w, T0 = aesTe[0], T1 = aesTe[1], T2 = aesTe[2], T3 = aesTe[3], S = aesSbox;
        s0 ^= w[0]; s1 ^= w[1]; s2 ^= w[2]; s3 ^= w[3];
        var k = 4;
        for (var r = 1; r < ks.rounds; r++, k += 4) {
            var t0 = T0[s0 >>> 24] ^ T1[(s1 >>> 16) & 255] ^ T2[(s2 >>> 8) & 255] ^ T3[s3 & 255] ^ w[k];
            var t1 = T0[s1 >>> 24] ^ T1[(s2 >>> 16) & 255] ^ T2[(s3 >>> 8) & 255] ^ T3[s0 & 255] ^ w[k + 1];
            var t2 = T0[s2 >>> 24] ^ T1[(s3 >>> 16) & 255] ^ T2[(s0 >>> 8) & 255] ^ T3[s1 & 255] ^ w[k + 2];
            var t3 = T0[s3 >>> 24] ^ T1[(s0 >>> 16) & 255] ^ T2[(s1 >>> 8) & 255] ^ T3[s2 & 255] ^ w[k + 3];
            s0 = t0; s1 = t1; s2 = t2; s3 = t3;
        }
        return [
            ((S[s0 >>> 24] << 24) | (S[(s1 >>> 16) & 255] << 16) | (S[(s2 >>> 8) & 255] << 8) | S[s3 & 255]) ^ w[k],
            ((S[s1 >>> 24] << 24) | (S[(s2 >>> 16) & 255] << 16) | (S[(s3 >>> 8) & 255] << 8) | S[s0 & 255]) ^ w[k + 1],
            ((S[s2 >>> 24] << 24) | (S[(s3 >>> 16) & 255] << 16) | (S[(s0 >>> 8) & 255] << 8) | S[s1 & 255]) ^ w[k + 2],
            ((S[s3 >>> 24] << 24) | (S[(s0 >>> 16) & 255] << 16) | (S[(s1 >>> 8) & 255] << 8) | S[s2 & 255]) ^ w[k + 3]
        ];
    }

    function wordsOf(bytes, off) {
        var out = [0, 0, 0, 0];
        for (var i = 0; i < 4; i++) {
            var o = off + 4 * i;
            out[i] = ((bytes[o] << 24) | (bytes[o + 1] << 16) | (bytes[o + 2] << 8) | bytes[o + 3]) >>> 0;
        }
        return out;
    }

    /* Z = X * H in GF(2^128) (GCM bit order); all 4-word big-endian */
    function gcmMultiply(x, h) {
        var z0 = 0, z1 = 0, z2 = 0, z3 = 0, v0 = h[0], v1 = h[1], v2 = h[2], v3 = h[3];
        for (var i = 0; i < 128; i++) {
            if ((x[i >> 5] >>> (31 - (i & 31))) & 1) { z0 ^= v0; z1 ^= v1; z2 ^= v2; z3 ^= v3; }
            var lsb = v3 & 1;
            v3 = (v3 >>> 1) | (v2 << 31); v2 = (v2 >>> 1) | (v1 << 31); v1 = (v1 >>> 1) | (v0 << 31); v0 = v0 >>> 1;
            if (lsb) v0 ^= 0xe1000000;
        }
        return [z0 >>> 0, z1 >>> 0, z2 >>> 0, z3 >>> 0];
    }

    /* table of X*H for every byte value at every byte position, so a block costs
     * 16 lookups instead of 128 bit steps; built once per key */
    function gcmTable(h) {
        var tab = new Uint32Array(16 * 256 * 4);
        for (var p = 0; p < 16; p++) {
            for (var bit = 0; bit < 8; bit++) {
                var x = [0, 0, 0, 0];
                x[p >> 2] = ((0x80 >>> bit) << (24 - 8 * (p & 3))) >>> 0;
                var m = gcmMultiply(x, h), at = ((p * 256) + (0x80 >>> bit)) * 4;
                tab[at] = m[0]; tab[at + 1] = m[1]; tab[at + 2] = m[2]; tab[at + 3] = m[3];
            }
            for (var b = 1; b < 256; b++) {
                var low = b & -b;
                if (low === b) continue;
                var dst = (p * 256 + b) * 4, a1 = (p * 256 + low) * 4, a2 = (p * 256 + (b ^ low)) * 4;
                for (var k = 0; k < 4; k++) tab[dst + k] = tab[a1 + k] ^ tab[a2 + k];
            }
        }
        return tab;
    }

    function gcmMultiplyTable(tab, x0, x1, x2, x3) {
        var z0 = 0, z1 = 0, z2 = 0, z3 = 0, words = [x0, x1, x2, x3];
        for (var p = 0; p < 16; p++) {
            var at = (p * 256 + ((words[p >> 2] >>> (24 - 8 * (p & 3))) & 255)) * 4;
            z0 ^= tab[at]; z1 ^= tab[at + 1]; z2 ^= tab[at + 2]; z3 ^= tab[at + 3];
        }
        return [z0 >>> 0, z1 >>> 0, z2 >>> 0, z3 >>> 0];
    }

    function AesStream(algorithm, key, iv, encrypt) {
        var m = /^aes-(128|192|256)-(gcm|ctr)$/.exec(String(algorithm).toLowerCase());
        if (!m) throw new Error("crypto: unsupported cipher " + algorithm);
        key = Buffer.from(key); iv = Buffer.from(iv);
        if (key.length * 8 !== +m[1]) throw new Error("Invalid key length");
        this.mode = m[2];
        this.encrypt = encrypt;
        // games open many files with one key: keep its schedule and GHASH table
        var cacheKey = key.toString("hex");
        if (!aesKeyCache || aesKeyCache.key !== cacheKey) aesKeyCache = {key: cacheKey, ks: aesExpandKey(key), htab: null, h: null};
        this.ks = aesKeyCache.ks;
        this.pos = 0;
        this.keystream = null;
        if (this.mode === "gcm") {
            if (!aesKeyCache.htab) {
                aesKeyCache.h = aesEncryptBlock(this.ks, 0, 0, 0, 0);
                aesKeyCache.htab = gcmTable(aesKeyCache.h);
            }
            this.h = aesKeyCache.h;
            var j0;
            if (iv.length === 12) j0 = wordsOf(Buffer.concat([iv, Buffer.from([0, 0, 0, 1])]), 0);
            else {
                var g = [0, 0, 0, 0];
                var padded = Buffer.alloc(Math.ceil(iv.length / 16) * 16 + 16);
                padded.set(iv, 0);
                var bits = iv.length * 8;
                padded[padded.length - 4] = (bits >>> 24) & 255; padded[padded.length - 3] = (bits >>> 16) & 255;
                padded[padded.length - 2] = (bits >>> 8) & 255; padded[padded.length - 1] = bits & 255;
                for (var o = 0; o < padded.length; o += 16) {
                    var blk = wordsOf(padded, o);
                    g = gcmMultiply([g[0] ^ blk[0], g[1] ^ blk[1], g[2] ^ blk[2], g[3] ^ blk[3]], this.h);
                }
                j0 = g;
            }
            this.j0 = j0;
            this.counter = [j0[0], j0[1], j0[2], j0[3]];
            this.htab = aesKeyCache.htab;
            this.ghash = [0, 0, 0, 0];
            this.ghashBuf = new Uint8Array(16);
            this.ghashLen = 0;
            this.aadLen = 0;
            this.dataLen = 0;
            this.authTag = null;
        }
        else {
            this.counter = wordsOf(iv, 0);
        }
    }

    AesStream.prototype._nextKeystream = function () {
        var c = this.counter;
        if (this.mode === "gcm") c[3] = (c[3] + 1) >>> 0;              // inc32
        var out = aesEncryptBlock(this.ks, c[0], c[1], c[2], c[3]);
        if (this.mode === "ctr") {                                      // full 128-bit increment
            for (var i = 3; i >= 0; i--) { c[i] = (c[i] + 1) >>> 0; if (c[i] !== 0) break; }
        }
        var bytes = new Uint8Array(16);
        for (var j = 0; j < 4; j++) {
            bytes[4 * j] = out[j] >>> 24; bytes[4 * j + 1] = (out[j] >>> 16) & 255;
            bytes[4 * j + 2] = (out[j] >>> 8) & 255; bytes[4 * j + 3] = out[j] & 255;
        }
        this.keystream = bytes;
    };

    AesStream.prototype._ghashBytes = function (bytes) {
        for (var i = 0; i < bytes.length; i++) {
            this.ghashBuf[this.ghashLen++] = bytes[i];
            if (this.ghashLen === 16) this._ghashFlush();
        }
    };

    AesStream.prototype._ghashFlush = function () {
        if (!this.ghashLen) return;
        for (var i = this.ghashLen; i < 16; i++) this.ghashBuf[i] = 0;
        var b = wordsOf(this.ghashBuf, 0), g = this.ghash;
        this.ghash = gcmMultiplyTable(this.htab, g[0] ^ b[0], g[1] ^ b[1], g[2] ^ b[2], g[3] ^ b[3]);
        this.ghashLen = 0;
    };

    AesStream.prototype.setAAD = function (aad) {
        if (this.mode !== "gcm") throw new Error("setAAD needs an AEAD cipher");
        aad = Buffer.from(aad);
        this._ghashBytes(aad);
        this._ghashFlush();
        this.aadLen += aad.length;
        return this;
    };

    AesStream.prototype.setAuthTag = function (tag) { this.authTag = Buffer.from(tag); return this; };
    AesStream.prototype.setAutoPadding = function () { return this; };

    AesStream.prototype.update = function (data, inputEncoding, outputEncoding) {
        if (typeof data === "string") data = Buffer.from(data, inputEncoding);
        var input = data instanceof Uint8Array ? data : Buffer.from(data);
        var out = Buffer.alloc(input.length);
        for (var i = 0; i < input.length; i++) {
            if ((this.pos & 15) === 0) this._nextKeystream();
            out[i] = input[i] ^ this.keystream[this.pos & 15];
            this.pos++;
        }
        if (this.mode === "gcm") {
            this._ghashBytes(this.encrypt ? out : input);
            this.dataLen += input.length;
        }
        return outputEncoding ? out.toString(outputEncoding) : out;
    };

    AesStream.prototype._tag = function () {
        this._ghashFlush();
        var a = this.aadLen * 8, c = this.dataLen * 8, g = this.ghash;
        var lens = [Math.floor(a / 0x100000000) >>> 0, a >>> 0, Math.floor(c / 0x100000000) >>> 0, c >>> 0];
        var s = gcmMultiplyTable(this.htab, g[0] ^ lens[0], g[1] ^ lens[1], g[2] ^ lens[2], g[3] ^ lens[3]);
        var e = aesEncryptBlock(this.ks, this.j0[0], this.j0[1], this.j0[2], this.j0[3]);
        var tag = Buffer.alloc(16);
        for (var j = 0; j < 4; j++) {
            var v = (s[j] ^ e[j]) >>> 0;
            tag[4 * j] = v >>> 24; tag[4 * j + 1] = (v >>> 16) & 255; tag[4 * j + 2] = (v >>> 8) & 255; tag[4 * j + 3] = v & 255;
        }
        return tag;
    };

    AesStream.prototype.final = function (outputEncoding) {
        if (this.mode === "gcm") {
            var tag = this._tag();
            if (this.encrypt) this.finalTag = tag;
            else {
                var expected = this.authTag;
                var ok = expected && expected.length >= 4 && expected.length <= 16;
                for (var i = 0; ok && i < expected.length; i++) if (expected[i] !== tag[i]) ok = false;
                if (!ok) throw new Error("Unsupported state or unable to authenticate data");
            }
        }
        var empty = Buffer.alloc(0);
        return outputEncoding ? "" : empty;
    };

    AesStream.prototype.getAuthTag = function () {
        if (!this.finalTag) throw new Error("getAuthTag: call final() first");
        return this.finalTag;
    };

    /* ---------- crypto hashes (createHash / createHmac) ----------
     * Node's are synchronous; WebCrypto's digest is a promise, so these are plain
     * JS. Games hash their own text, e.g. to check a translation matches the data. */

    var hashK256 = [
        0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
        0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
        0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
        0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
        0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
        0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
        0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2
    ];
    var hashK512 = null;

    // message padded to whole blocks with the bit length at the end (big or little endian)
    function hashPad(bytes, blockSize, lengthBytes, littleEndian) {
        var total = Math.ceil((bytes.length + 1 + lengthBytes) / blockSize) * blockSize;
        var out = new Uint8Array(total);
        out.set(bytes);
        out[bytes.length] = 0x80;
        var bits = bytes.length * 8;
        for (var i = 0; i < 8; i++) {
            var b = Math.floor(bits / Math.pow(2, 8 * i)) & 0xff;
            if (littleEndian) out[total - lengthBytes + i] = b;
            else out[total - 1 - i] = b;
        }
        return out;
    }

    function hashWords(words, littleEndian) {
        var out = new Uint8Array(words.length * 4);
        var view = new DataView(out.buffer);
        for (var i = 0; i < words.length; i++) view.setUint32(i * 4, words[i] >>> 0, littleEndian);
        return out;
    }

    function rotr(x, n) { return (x >>> n) | (x << (32 - n)); }

    function sha256(bytes, is224) {
        var h = is224 ? [0xc1059ed8, 0x367cd507, 0x3070dd17, 0xf70e5939, 0xffc00b31, 0x68581511, 0x64f98fa7, 0xbefa4fa4]
                      : [0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19];
        var m = hashPad(bytes, 64, 8, false), view = new DataView(m.buffer), w = new Int32Array(64);
        for (var o = 0; o < m.length; o += 64) {
            for (var t = 0; t < 16; t++) w[t] = view.getInt32(o + t * 4);
            for (t = 16; t < 64; t++) {
                var s0 = rotr(w[t - 15], 7) ^ rotr(w[t - 15], 18) ^ (w[t - 15] >>> 3);
                var s1 = rotr(w[t - 2], 17) ^ rotr(w[t - 2], 19) ^ (w[t - 2] >>> 10);
                w[t] = (w[t - 16] + s0 + w[t - 7] + s1) | 0;
            }
            var a = h[0], b = h[1], c = h[2], d = h[3], e = h[4], f = h[5], g = h[6], k = h[7];
            for (t = 0; t < 64; t++) {
                var t1 = (k + (rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25)) + ((e & f) ^ (~e & g)) + hashK256[t] + w[t]) | 0;
                var t2 = ((rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22)) + ((a & b) ^ (a & c) ^ (b & c))) | 0;
                k = g; g = f; f = e; e = (d + t1) | 0; d = c; c = b; b = a; a = (t1 + t2) | 0;
            }
            h[0] = (h[0] + a) | 0; h[1] = (h[1] + b) | 0; h[2] = (h[2] + c) | 0; h[3] = (h[3] + d) | 0;
            h[4] = (h[4] + e) | 0; h[5] = (h[5] + f) | 0; h[6] = (h[6] + g) | 0; h[7] = (h[7] + k) | 0;
        }
        return hashWords(is224 ? h.slice(0, 7) : h, false);
    }

    function sha1(bytes) {
        var h = [0x67452301, 0xefcdab89, 0x98badcfe, 0x10325476, 0xc3d2e1f0];
        var m = hashPad(bytes, 64, 8, false), view = new DataView(m.buffer), w = new Int32Array(80);
        for (var o = 0; o < m.length; o += 64) {
            for (var t = 0; t < 16; t++) w[t] = view.getInt32(o + t * 4);
            for (t = 16; t < 80; t++) { var x = w[t - 3] ^ w[t - 8] ^ w[t - 14] ^ w[t - 16]; w[t] = (x << 1) | (x >>> 31); }
            var a = h[0], b = h[1], c = h[2], d = h[3], e = h[4];
            for (t = 0; t < 80; t++) {
                var f, k;
                if (t < 20) { f = (b & c) | (~b & d); k = 0x5a827999; }
                else if (t < 40) { f = b ^ c ^ d; k = 0x6ed9eba1; }
                else if (t < 60) { f = (b & c) | (b & d) | (c & d); k = 0x8f1bbcdc; }
                else { f = b ^ c ^ d; k = 0xca62c1d6; }
                var tmp = (((a << 5) | (a >>> 27)) + f + e + k + w[t]) | 0;
                e = d; d = c; c = (b << 30) | (b >>> 2); b = a; a = tmp;
            }
            h[0] = (h[0] + a) | 0; h[1] = (h[1] + b) | 0; h[2] = (h[2] + c) | 0; h[3] = (h[3] + d) | 0; h[4] = (h[4] + e) | 0;
        }
        return hashWords(h, false);
    }

    function md5(bytes) {
        var s = [7, 12, 17, 22, 5, 9, 14, 20, 4, 11, 16, 23, 6, 10, 15, 21], k = [];
        for (var i = 0; i < 64; i++) k[i] = Math.floor(Math.abs(Math.sin(i + 1)) * 4294967296) | 0;
        var h = [0x67452301, 0xefcdab89, 0x98badcfe, 0x10325476];
        var m = hashPad(bytes, 64, 8, true), view = new DataView(m.buffer), w = new Int32Array(16);
        for (var o = 0; o < m.length; o += 64) {
            for (var t = 0; t < 16; t++) w[t] = view.getInt32(o + t * 4, true);
            var a = h[0], b = h[1], c = h[2], d = h[3];
            for (t = 0; t < 64; t++) {
                var f, g;
                if (t < 16) { f = (b & c) | (~b & d); g = t; }
                else if (t < 32) { f = (d & b) | (~d & c); g = (5 * t + 1) % 16; }
                else if (t < 48) { f = b ^ c ^ d; g = (3 * t + 5) % 16; }
                else { f = c ^ (b | ~d); g = (7 * t) % 16; }
                var r = s[(t >> 4) * 4 + (t & 3)], sum = (a + f + k[t] + w[g]) | 0;
                a = d; d = c; c = b; b = (b + ((sum << r) | (sum >>> (32 - r)))) | 0;
            }
            h[0] = (h[0] + a) | 0; h[1] = (h[1] + b) | 0; h[2] = (h[2] + c) | 0; h[3] = (h[3] + d) | 0;
        }
        return hashWords(h, true);
    }

    // SHA-512/384 with BigInt words
    function sha512(bytes, is384) {
        var mask = (1n << 64n) - 1n;
        if (!hashK512) {
            hashK512 = ["428a2f98d728ae22", "7137449123ef65cd", "b5c0fbcfec4d3b2f", "e9b5dba58189dbbc", "3956c25bf348b538", "59f111f1b605d019",
                "923f82a4af194f9b", "ab1c5ed5da6d8118", "d807aa98a3030242", "12835b0145706fbe", "243185be4ee4b28c", "550c7dc3d5ffb4e2",
                "72be5d74f27b896f", "80deb1fe3b1696b1", "9bdc06a725c71235", "c19bf174cf692694", "e49b69c19ef14ad2", "efbe4786384f25e3",
                "0fc19dc68b8cd5b5", "240ca1cc77ac9c65", "2de92c6f592b0275", "4a7484aa6ea6e483", "5cb0a9dcbd41fbd4", "76f988da831153b5",
                "983e5152ee66dfab", "a831c66d2db43210", "b00327c898fb213f", "bf597fc7beef0ee4", "c6e00bf33da88fc2", "d5a79147930aa725",
                "06ca6351e003826f", "142929670a0e6e70", "27b70a8546d22ffc", "2e1b21385c26c926", "4d2c6dfc5ac42aed", "53380d139d95b3df",
                "650a73548baf63de", "766a0abb3c77b2a8", "81c2c92e47edaee6", "92722c851482353b", "a2bfe8a14cf10364", "a81a664bbc423001",
                "c24b8b70d0f89791", "c76c51a30654be30", "d192e819d6ef5218", "d69906245565a910", "f40e35855771202a", "106aa07032bbd1b8",
                "19a4c116b8d2d0c8", "1e376c085141ab53", "2748774cdf8eeb99", "34b0bcb5e19b48a8", "391c0cb3c5c95a63", "4ed8aa4ae3418acb",
                "5b9cca4f7763e373", "682e6ff3d6b2b8a3", "748f82ee5defb2fc", "78a5636f43172f60", "84c87814a1f0ab72", "8cc702081a6439ec",
                "90befffa23631e28", "a4506cebde82bde9", "bef9a3f7b2c67915", "c67178f2e372532b", "ca273eceea26619c", "d186b8c721c0c207",
                "eada7dd6cde0eb1e", "f57d4f7fee6ed178", "06f067aa72176fba", "0a637dc5a2c898a6", "113f9804bef90dae", "1b710b35131c471b",
                "28db77f523047d84", "32caab7b40c72493", "3c9ebe0a15c9bebc", "431d67c49c100d4c", "4cc5d4becb3e42b6", "597f299cfc657e2a",
                "5fcb6fab3ad6faec", "6c44198c4a475817"].map(function (x) { return BigInt("0x" + x); });
        }
        var h = (is384 ? ["cbbb9d5dc1059ed8", "629a292a367cd507", "9159015a3070dd17", "152fecd8f70e5939", "67332667ffc00b31", "8eb44a8768581511", "db0c2e0d64f98fa7", "47b5481dbefa4fa4"]
                       : ["6a09e667f3bcc908", "bb67ae8584caa73b", "3c6ef372fe94f82b", "a54ff53a5f1d36f1", "510e527fade682d1", "9b05688c2b3e6c1f", "1f83d9abfb41bd6b", "5be0cd19137e2179"])
            .map(function (x) { return BigInt("0x" + x); });
        function r(x, n) { return ((x >> n) | (x << (64n - n))) & mask; }
        var m = hashPad(bytes, 128, 16, false), view = new DataView(m.buffer), w = new Array(80);
        for (var o = 0; o < m.length; o += 128) {
            for (var t = 0; t < 16; t++) w[t] = view.getBigUint64(o + t * 8);
            for (t = 16; t < 80; t++) {
                var s0 = r(w[t - 15], 1n) ^ r(w[t - 15], 8n) ^ (w[t - 15] >> 7n);
                var s1 = r(w[t - 2], 19n) ^ r(w[t - 2], 61n) ^ (w[t - 2] >> 6n);
                w[t] = (w[t - 16] + s0 + w[t - 7] + s1) & mask;
            }
            var a = h[0], b = h[1], c = h[2], d = h[3], e = h[4], f = h[5], g = h[6], k = h[7];
            for (t = 0; t < 80; t++) {
                var t1 = (k + (r(e, 14n) ^ r(e, 18n) ^ r(e, 41n)) + ((e & f) ^ (~e & mask & g)) + hashK512[t] + w[t]) & mask;
                var t2 = ((r(a, 28n) ^ r(a, 34n) ^ r(a, 39n)) + ((a & b) ^ (a & c) ^ (b & c))) & mask;
                k = g; g = f; f = e; e = (d + t1) & mask; d = c; c = b; b = a; a = (t1 + t2) & mask;
            }
            h[0] = (h[0] + a) & mask; h[1] = (h[1] + b) & mask; h[2] = (h[2] + c) & mask; h[3] = (h[3] + d) & mask;
            h[4] = (h[4] + e) & mask; h[5] = (h[5] + f) & mask; h[6] = (h[6] + g) & mask; h[7] = (h[7] + k) & mask;
        }
        var words = is384 ? h.slice(0, 6) : h, out = new Uint8Array(words.length * 8), outView = new DataView(out.buffer);
        words.forEach(function (x, i) { outView.setBigUint64(i * 8, x); });
        return out;
    }

    var hashFunctions = {
        md5: [md5, 64], sha1: [sha1, 64], sha224: [function (b) { return sha256(b, true); }, 64], sha256: [sha256, 64],
        sha384: [function (b) { return sha512(b, true); }, 128], sha512: [sha512, 128]
    };

    function hashFunction(algorithm) {
        var name = String(algorithm).toLowerCase().replace(/^rsa-/, "").replace("-", "");
        var entry = hashFunctions[name];
        if (!entry) throw new Error("Digest method not supported: " + algorithm);
        return entry;
    }

    function hashInput(data, encoding) {
        if (typeof data === "string") return Buffer.from(data, encoding === "utf-8" ? "utf8" : encoding);
        if (data instanceof ArrayBuffer) return new Uint8Array(data);
        if (ArrayBuffer.isView(data)) return new Uint8Array(data.buffer, data.byteOffset, data.byteLength);
        throw new TypeError("The \"data\" argument must be of type string or an instance of Buffer, TypedArray, or DataView.");
    }

    function HashStream(algorithm, key) {
        this.fn = hashFunction(algorithm);
        this.parts = [];
        this.done = false;
        if (key !== undefined) {
            var block = this.fn[1], k = hashInput(key);
            if (k.length > block) k = this.fn[0](k);
            this.innerPad = new Uint8Array(block); this.outerPad = new Uint8Array(block);
            for (var i = 0; i < block; i++) { var b = i < k.length ? k[i] : 0; this.innerPad[i] = b ^ 0x36; this.outerPad[i] = b ^ 0x5c; }
            this.parts.push(this.innerPad);
        }
    }

    HashStream.prototype.update = function (data, inputEncoding) {
        if (this.done) throw new Error("Digest already called");
        this.parts.push(Uint8Array.from(hashInput(data, inputEncoding)));
        return this;
    };

    HashStream.prototype.digest = function (outputEncoding) {
        if (this.done) throw new Error("Digest already called");
        this.done = true;
        var result = this.fn[0](Buffer.concat(this.parts));
        if (this.outerPad) result = this.fn[0](Buffer.concat([this.outerPad, result]));
        var out = Buffer._wrap(result);
        return outputEncoding && outputEncoding !== "buffer" ? out.toString(outputEncoding) : out;
    };

    HashStream.prototype.copy = function () {
        var copy = Object.create(HashStream.prototype);
        copy.fn = this.fn; copy.parts = this.parts.slice(); copy.done = false;
        copy.innerPad = this.innerPad; copy.outerPad = this.outerPad;
        return copy;
    };

    var nodeCrypto = {
        createDecipheriv: function (algorithm, key, iv) { return new AesStream(algorithm, key, iv, false); },
        createCipheriv: function (algorithm, key, iv) { return new AesStream(algorithm, key, iv, true); },
        randomBytes: function (size) {
            var bytes = Buffer.alloc(size);
            for (var o = 0; o < size; o += 65536) window.crypto.getRandomValues(bytes.subarray(o, Math.min(size, o + 65536)));
            return bytes;
        },
        getCiphers: function () { return ["aes-128-ctr", "aes-128-gcm", "aes-192-ctr", "aes-192-gcm", "aes-256-ctr", "aes-256-gcm"]; },
        createHash: function (algorithm) { return new HashStream(algorithm); },
        createHmac: function (algorithm, key) { return new HashStream(algorithm, key); },
        getHashes: function () { return Object.keys(hashFunctions); },
        hash: function (algorithm, data, outputEncoding) { return new HashStream(algorithm).update(data).digest(outputEncoding === undefined ? "hex" : outputEncoding); },
        // RFC 5869 over our HMAC; an empty salt is the same as HashLen zero bytes
        hkdfSync: function (digest, ikm, salt, info, keylen) {
            var prk = new HashStream(digest, salt === undefined || salt === null ? "" : salt).update(ikm === undefined ? "" : ikm).digest();
            var out = new Uint8Array(keylen), prev = new Uint8Array(0), pos = 0;
            for (var i = 1; pos < keylen; i++) {
                var t = new HashStream(digest, prk).update(prev).update(info === undefined || info === null ? "" : info).update(Uint8Array.of(i)).digest();
                out.set(t.subarray(0, Math.min(t.length, keylen - pos)), pos);
                pos += t.length;
                prev = t;
            }
            return out.buffer;
        },
        hkdf: function (digest, ikm, salt, info, keylen, callback) {
            var result, error = null;
            try { result = nodeCrypto.hkdfSync(digest, ikm, salt, info, keylen); } catch (e) { error = e; }
            setTimeout(function () { callback(error, result); }, 0);
        }
    };

    /* ---------- path (posix style, accepts backslashes) ---------- */

    function normalizeSlashes(p) { return String(p).replace(/\\/g, "/"); }

    var path = {
        sep: "/",
        delimiter: ";",
        normalize: function (p) {
            p = normalizeSlashes(p);
            var absolute = p.charAt(0) === "/";
            var trailing = p.length > 1 && p.charAt(p.length - 1) === "/";
            var parts = [];
            p.split("/").forEach(function (part) {
                if (!part || part === ".") return;
                if (part === "..") { if (parts.length && parts[parts.length - 1] !== "..") parts.pop(); else if (!absolute) parts.push(".."); }
                else parts.push(part);
            });
            var result = (absolute ? "/" : "") + parts.join("/");
            if (trailing && parts.length) result += "/";
            return result || (absolute ? "/" : ".");
        },
        join: function () {
            var parts = Array.prototype.filter.call(arguments, function (a) { return a !== ""; });
            return parts.length ? path.normalize(parts.join("/")) : ".";
        },
        resolve: function () {
            var result = "";
            for (var i = arguments.length - 1; i >= 0 && result.charAt(0) !== "/"; i--) {
                var a = normalizeSlashes(arguments[i]);
                if (a) result = a + (result ? "/" + result : "");
            }
            if (result.charAt(0) !== "/") result = "/" + result;
            result = path.normalize(result);
            return result.length > 1 ? result.replace(/\/$/, "") : result;
        },
        dirname: function (p) {
            p = normalizeSlashes(p).replace(/\/+$/, "");
            var i = p.lastIndexOf("/");
            if (i < 0) return ".";
            return i === 0 ? "/" : p.substring(0, i);
        },
        basename: function (p, ext) {
            var base = normalizeSlashes(p).replace(/\/+$/, "");
            base = base.substring(base.lastIndexOf("/") + 1);
            if (ext && base.slice(-ext.length) === ext) base = base.slice(0, -ext.length);
            return base;
        },
        extname: function (p) {
            var base = path.basename(p);
            var i = base.lastIndexOf(".");
            return i > 0 ? base.substring(i) : "";
        },
        isAbsolute: function (p) { return normalizeSlashes(p).charAt(0) === "/"; },
        relative: function (from, to) {
            var a = path.resolve(from).split("/").filter(Boolean), b = path.resolve(to).split("/").filter(Boolean);
            while (a.length && b.length && a[0] === b[0]) { a.shift(); b.shift(); }
            return a.map(function () { return ".."; }).concat(b).join("/");
        },
        parse: function (p) {
            var base = path.basename(p), ext = path.extname(p);
            return {root: path.isAbsolute(p) ? "/" : "", dir: path.dirname(p), base: base, ext: ext, name: ext ? base.slice(0, -ext.length) : base};
        },
        format: function (o) { return (o.dir ? o.dir + "/" : o.root || "") + (o.base || (o.name || "") + (o.ext || "")); }
    };
    path.posix = path;
    path.win32 = path;

    /* ---------- fs ---------- */

    function toPath(p) {
        if (p && typeof p === "object" && p.href) p = p.pathname;
        p = normalizeSlashes(p);
        return path.resolve(p);
    }

    function fsError(code, syscall, p) {
        var messages = {ENOENT: "no such file or directory", EEXIST: "file already exists", EIO: "i/o error", ENOTDIR: "not a directory"};
        var error = new Error(code + ": " + (messages[code] || "error") + ", " + syscall + " '" + p + "'");
        error.code = code;
        error.errno = code === "ENOENT" ? -2 : -5;
        error.syscall = syscall;
        error.path = p;
        return error;
    }

    function encodingOf(options) {
        if (typeof options === "string") return options;
        return options && options.encoding ? options.encoding : null;
    }

    function makeStats(info) {
        var mtime = new Date(info.mtime);
        return {
            size: info.size, mtime: mtime, mtimeMs: info.mtime, ctime: mtime, atime: mtime, birthtime: mtime, mode: info.dir ? 0o40755 : 0o100644,
            isFile: function () { return !info.dir; },
            isDirectory: function () { return info.dir; },
            isSymbolicLink: function () { return false; }
        };
    }

    var FS_CACHE_TTL = 2000;
    var FS_TEXT_CACHE_MAX_LEN = 524288;
    var FS_TEXT_CACHE_MAX_ENTRIES = 32;
    var fsGen = 0;
    var dirCache = Object.create(null);
    var statCache = Object.create(null);
    var textCache = Object.create(null);
    var textCacheKeys = [];

    function invalidateFsCache() {
        fsGen++;
        dirCache = Object.create(null);
        statCache = Object.create(null);
        textCache = Object.create(null);
        textCacheKeys = [];
    }

    function getStatRaw(file) {
        var now = Date.now();
        var cached = statCache[file];
        if (cached && (now - cached.ts) < FS_CACHE_TTL) return cached.info;
        var info = bridge.stat(file);
        statCache[file] = {ts: now, info: info != null ? info : null};
        return info != null ? info : null;
    }

    function getDirEntry(dir) {
        var now = Date.now();
        var cached = dirCache[dir];
        if (cached && (now - cached.ts) < FS_CACHE_TTL) return cached;
        var raw = bridge.readdir(dir);
        if (raw == null) {
            cached = {ts: now, names: null, exact: null, lower: null};
            dirCache[dir] = cached;
            return cached;
        }
        var names = JSON.parse(raw);
        var exact = Object.create(null);
        var lower = Object.create(null);
        for (var i = 0; i < names.length; i++) {
            exact[names[i]] = true;
            lower[names[i].toLowerCase()] = true;
        }
        cached = {ts: now, names: names, exact: exact, lower: lower};
        dirCache[dir] = cached;
        return cached;
    }

    function readTextCached(file) {
        var now = Date.now();
        var cached = textCache[file];
        if (cached && (now - cached.ts) < FS_CACHE_TTL) return cached.text;
        var text = bridge.readText(file);
        if (text != null && text.length <= FS_TEXT_CACHE_MAX_LEN) {
            if (!textCache[file]) {
                textCacheKeys.push(file);
                if (textCacheKeys.length > FS_TEXT_CACHE_MAX_ENTRIES) {
                    delete textCache[textCacheKeys.shift()];
                }
            }
            textCache[file] = {ts: now, text: text};
        }
        return text;
    }

    // A file the page asked for a moment ago can still be on its way through the game server. On Windows
    // NW.js the open file survives an unlink, so games delete a cache file right after starting to load it
    // ("clear cache" at scene start). Such a delete hides the file at once and removes it a little later.
    var UNLINK_GRACE_MS = 5000;
    var recentLoads = Object.create(null);
    var pendingUnlinks = Object.create(null);

    function noteGameLoad(url) {
        try {
            var u = new URL(String(url), location.href);
            if (u.host !== location.host) return;
            recentLoads[path.resolve(decodeURIComponent(u.pathname))] = Date.now();
        }
        catch (e) {}
    }

    function cancelPendingUnlink(file) {
        if (!pendingUnlinks[file]) return;
        clearTimeout(pendingUnlinks[file]);
        delete pendingUnlinks[file];
    }

    var nextFd = 10;
    var openFds = Object.create(null);

    var fs = {
        constants: {F_OK: 0, R_OK: 4, W_OK: 2, X_OK: 1},

        existsSync: function (p) {
            var file = toPath(p);
            if (pendingUnlinks[file]) return false;
            // "is the cached image there? then load it" (the load may be queued until after a cache clear)
            if (fs._exists(file)) {
                recentLoads[file] = Date.now();
                return true;
            }
            return false;
        },

        _exists: function (file) {
            if (file === "/") return getStatRaw("/") != null;
            var now = Date.now();
            var sc = statCache[file];
            if (sc && (now - sc.ts) < FS_CACHE_TTL) return sc.info != null;
            var de = getDirEntry(path.dirname(file));
            if (de.names == null) return false;
            var base = path.basename(file);
            if (de.exact[base]) return true;
            if (!de.lower[base.toLowerCase()]) return false;
            return getStatRaw(file) != null;
        },

        statSync: function (p, options) {
            var info = pendingUnlinks[toPath(p)] ? null : getStatRaw(toPath(p));
            if (info == null) {
                if (options && options.throwIfNoEntry === false) return undefined;
                throw fsError("ENOENT", "stat", p);
            }
            return makeStats(JSON.parse(info));
        },

        accessSync: function (p) {
            if (!fs.existsSync(p)) throw fsError("ENOENT", "access", p);
        },

        readFileSync: function (p, options) {
            var encoding = encodingOf(options);
            var file = toPath(p);
            if (pendingUnlinks[file]) throw fsError("ENOENT", "open", p);
            if (encoding === "utf8" || encoding === "utf-8") {
                var text = readTextCached(file);
                if (text == null) throw fsError("ENOENT", "open", p);
                return text;
            }
            var data = bridge.readBase64(file);
            if (data == null) throw fsError("ENOENT", "open", p);
            if (encoding === "base64") return data;
            var buffer = Buffer._wrap(base64ToBytes(data));
            return encoding ? buffer.toString(encoding) : buffer;
        },

        writeFileSync: function (p, data, options) {
            fs._write(p, data, options, false);
        },

        appendFileSync: function (p, data, options) {
            fs._write(p, data, options, true);
        },

        _write: function (p, data, options, append) {
            var file = toPath(p), ok;
            var encoding = encodingOf(options);
            if (options && options.flag && options.flag.charAt(0) === "a") append = true;
            if (pendingUnlinks[file]) {
                // the old file is gone for the game: a write starts a new one
                cancelPendingUnlink(file);
                append = false;
            }
            if (typeof data === "string") {
                ok = encoding === "base64" ? bridge.writeBase64(file, data, append) : bridge.writeText(file, data, append);
            }
            else {
                var bytes = data instanceof ArrayBuffer ? new Uint8Array(data) : new Uint8Array(data.buffer, data.byteOffset, data.byteLength);
                ok = bridge.writeBase64(file, bytesToBase64(bytes), append);
            }
            invalidateFsCache();
            if (!ok) throw fsError("ENOENT", "open", p);
        },

        mkdirSync: function (p, options) {
            var recursive = !!(options && typeof options === "object" && options.recursive);
            var file = toPath(p);
            var ok = bridge.mkdir(file, recursive);
            invalidateFsCache();
            if (!ok) {
                throw fsError(getStatRaw(file) != null ? "EEXIST" : "ENOENT", "mkdir", p);
            }
        },

        readdirSync: function (p, options) {
            var dir = toPath(p);
            var de = getDirEntry(dir);
            if (de.names == null) throw fsError("ENOENT", "scandir", p);
            var names = de.names.filter(function (name) { return !pendingUnlinks[path.join(dir, name)]; });
            if (options && options.withFileTypes) {
                return names.map(function (name) {
                    var stats = fs.statSync(path.join(dir, name));
                    return {name: name, isFile: stats.isFile, isDirectory: stats.isDirectory, isSymbolicLink: stats.isSymbolicLink};
                });
            }
            return names;
        },

        unlinkSync: function (p) {
            var file = toPath(p);
            if (pendingUnlinks[file]) throw fsError("ENOENT", "unlink", p);
            var loaded = recentLoads[file];
            if (loaded && Date.now() - loaded < UNLINK_GRACE_MS && getStatRaw(file) != null) {
                pendingUnlinks[file] = setTimeout(function () {
                    delete pendingUnlinks[file];
                    bridge.unlink(file);
                    invalidateFsCache();
                }, UNLINK_GRACE_MS);
                invalidateFsCache();
                return;
            }
            var ok = bridge.unlink(file);
            invalidateFsCache();
            if (!ok) throw fsError("ENOENT", "unlink", p);
        },

        rmdirSync: function (p) {
            var ok = bridge.rmdir(toPath(p));
            invalidateFsCache();
            if (!ok) throw fsError("ENOENT", "rmdir", p);
        },

        rmSync: function (p, options) {
            var file = toPath(p), info = getStatRaw(file);
            if (info == null) {
                if (options && options.force) return;
                throw fsError("ENOENT", "rm", p);
            }
            if (JSON.parse(info).dir) {
                if (options && options.recursive) fs.readdirSync(file).forEach(function (name) { fs.rmSync(path.join(file, name), options); });
                fs.rmdirSync(file);
            }
            else fs.unlinkSync(file);
        },

        renameSync: function (from, to) {
            cancelPendingUnlink(toPath(to));
            var ok = bridge.rename(toPath(from), toPath(to));
            invalidateFsCache();
            if (!ok) throw fsError("ENOENT", "rename", from);
        },

        copyFileSync: function (from, to) {
            fs.writeFileSync(to, fs.readFileSync(from));
        },

        openSync: function (p, flags) {
            var file = toPath(p);
            var mode = typeof flags === "string" ? flags : "r";
            if (mode.charAt(0) === "r") {
                var info = getStatRaw(file);
                if (info == null) throw fsError("ENOENT", "open", p);
                if (JSON.parse(info).dir) throw fsError("EISDIR", "open", p);
            }
            var fd = nextFd++;
            openFds[fd] = {path: file, flags: mode, pos: 0};
            return fd;
        },

        readSync: function (fd, buffer, offset, length, position) {
            var entry = openFds[fd];
            if (!entry) throw fsError("EBADF", "read", String(fd));
            if (offset && typeof offset === "object") {
                var opts = offset;
                offset = opts.offset || 0;
                length = opts.length === undefined ? buffer.byteLength - offset : opts.length;
                position = opts.position;
            }
            offset = offset || 0;
            length = length || 0;
            if (length <= 0) return 0;
            var useCurPos = position === null || position === undefined;
            var readPos = useCurPos ? entry.pos : position;
            var b64 = bridge.readBase64Range(entry.path, readPos, length);
            if (b64 == null) throw fsError("EIO", "read", entry.path);
            if (!b64) return 0;
            var bytes = base64ToBytes(b64);
            var target = buffer instanceof Uint8Array
                ? buffer
                : new Uint8Array(buffer.buffer, buffer.byteOffset, buffer.byteLength);
            var count = Math.min(bytes.length, Math.max(0, target.length - offset));
            if (count > 0) target.set(bytes.subarray(0, count), offset);
            if (useCurPos) entry.pos += count;
            return count;
        },

        fstatSync: function (fd) {
            var entry = openFds[fd];
            if (!entry) throw fsError("EBADF", "fstat", String(fd));
            return fs.statSync(entry.path);
        },

        closeSync: function (fd) {
            if (!openFds[fd]) throw fsError("EBADF", "close", String(fd));
            delete openFds[fd];
        },

        watch: function () { return {close: noop, on: noop}; },
        watchFile: noop,
        unwatchFile: noop
    };
    fs.lstatSync = fs.statSync;
    fs.realpathSync = function (p) { return toPath(p); };

    // callback versions run the sync call on the next tick
    function callbackVersion(syncName, hasResult) {
        return function () {
            var args = Array.prototype.slice.call(arguments);
            var callback = typeof args[args.length - 1] === "function" ? args.pop() : noop;
            setTimeout(function () {
                var result;
                try { result = fs[syncName].apply(fs, args); }
                catch (error) { callback(error); return; }
                if (hasResult) callback(null, result); else callback(null);
            }, 0);
        };
    }

    [["readFile", "readFileSync", true], ["writeFile", "writeFileSync", false], ["appendFile", "appendFileSync", false],
     ["mkdir", "mkdirSync", false], ["readdir", "readdirSync", true], ["unlink", "unlinkSync", false],
     ["rmdir", "rmdirSync", false], ["rm", "rmSync", false], ["rename", "renameSync", false], ["stat", "statSync", true],
     ["lstat", "statSync", true], ["access", "accessSync", false], ["copyFile", "copyFileSync", false],
     ["realpath", "realpathSync", true]].forEach(function (names) {
        fs[names[0]] = callbackVersion(names[1], names[2]);
    });

    fs.exists = function (p, callback) {
        var result = fs.existsSync(p);
        setTimeout(function () { if (callback) callback(result); }, 0);
    };

    fs.promises = {};
    ["readFile", "writeFile", "appendFile", "mkdir", "readdir", "unlink", "rmdir", "rm", "rename", "stat", "lstat", "access", "copyFile", "realpath"].forEach(function (name) {
        fs.promises[name] = function () {
            var args = Array.prototype.slice.call(arguments);
            return new Promise(function (resolve, reject) {
                fs[name].apply(fs, args.concat([function (error, result) { if (error) reject(error); else resolve(result); }]));
            });
        };
    });

    // fs.promises.open: a FileHandle over the sync fd calls
    function FileHandle(fd) { this.fd = fd; }
    function handleCall(fn) {
        return new Promise(function (resolve, reject) {
            setTimeout(function () { try { resolve(fn()); } catch (e) { reject(e); } }, 0);
        });
    }
    FileHandle.prototype.read = function (buffer, offset, length, position) {
        var fd = this.fd;
        return handleCall(function () {
            if (!buffer || !(ArrayBuffer.isView(buffer))) {
                var opts = buffer || {};
                buffer = opts.buffer || Buffer.alloc(16384);
                offset = opts.offset; length = opts.length; position = opts.position;
            }
            else if (offset && typeof offset === "object") {
                position = offset.position; length = offset.length; offset = offset.offset;
            }
            offset = offset || 0;
            if (length === undefined || length === null) length = buffer.byteLength - offset;
            return {bytesRead: fs.readSync(fd, buffer, offset, length, position), buffer: buffer};
        });
    };
    FileHandle.prototype.readFile = function (options) {
        var fd = this.fd;
        return handleCall(function () { return fs.readFileSync(openFds[fd] ? openFds[fd].path : "", options); });
    };
    FileHandle.prototype.writeFile = function (data, options) {
        var fd = this.fd;
        return handleCall(function () { return fs.writeFileSync(openFds[fd] ? openFds[fd].path : "", data, options); });
    };
    FileHandle.prototype.stat = function () {
        var fd = this.fd;
        return handleCall(function () { return fs.fstatSync(fd); });
    };
    FileHandle.prototype.close = function () {
        var fd = this.fd;
        return handleCall(function () { if (openFds[fd]) fs.closeSync(fd); });
    };
    fs.promises.open = function (p, flags) {
        return handleCall(function () { return new FileHandle(fs.openSync(p, flags)); });
    };

    /* ---------- os, process, events ---------- */

    var os = {
        EOL: "\r\n",
        platform: function () { return "win32"; },
        type: function () { return "Windows_NT"; },
        release: function () { return "10.0.19045"; },
        arch: function () { return "x64"; },
        homedir: function () { return "/"; },
        tmpdir: function () { return "/"; },
        hostname: function () { return "winlator"; },
        cpus: function () { return []; },
        totalmem: function () { return 4 * 1024 * 1024 * 1024; },
        freemem: function () { return 2 * 1024 * 1024 * 1024; },
        userInfo: function () { return {username: "xuser", homedir: "/"}; },
        networkInterfaces: function () { return {}; }
    };

    function EventEmitter() { this._events = {}; }
    // stream classes in npm packages inherit without calling the constructor
    Object.defineProperty(EventEmitter.prototype, "_events", {
        configurable: true,
        get: function () { var events = {}; Object.defineProperty(this, "_events", {value: events, writable: true, configurable: true}); return events; },
        set: function (value) { Object.defineProperty(this, "_events", {value: value, writable: true, configurable: true}); }
    });
    EventEmitter.prototype.on = function (name, listener) { (this._events[name] = this._events[name] || []).push(listener); return this; };
    EventEmitter.prototype.addListener = EventEmitter.prototype.on;
    EventEmitter.prototype.once = function (name, listener) {
        var self = this;
        function wrapper() { self.off(name, wrapper); listener.apply(self, arguments); }
        return this.on(name, wrapper);
    };
    EventEmitter.prototype.off = function (name, listener) {
        var list = this._events[name];
        if (list) this._events[name] = list.filter(function (l) { return l !== listener; });
        return this;
    };
    EventEmitter.prototype.removeListener = EventEmitter.prototype.off;
    EventEmitter.prototype.removeAllListeners = function (name) { if (name) delete this._events[name]; else this._events = {}; return this; };
    EventEmitter.prototype.emit = function (name) {
        var args = Array.prototype.slice.call(arguments, 1), list = this._events[name];
        if (!list) return false;
        list.slice().forEach(function (l) { l.apply(this, args); }, this);
        return true;
    };
    EventEmitter.prototype.prependListener = function (name, listener) { (this._events[name] = this._events[name] || []).unshift(listener); return this; };
    EventEmitter.prototype.listeners = function (name) { return (this._events[name] || []).slice(); };
    EventEmitter.prototype.listenerCount = function (name) { return (this._events[name] || []).length; };
    EventEmitter.prototype.eventNames = function () { return Object.keys(this._events); };
    EventEmitter.prototype.setMaxListeners = function () { return this; };
    EventEmitter.prototype.getMaxListeners = function () { return 10; };
    EventEmitter.listenerCount = function (emitter, name) { return emitter.listenerCount(name); };
    EventEmitter.defaultMaxListeners = 10;
    EventEmitter.EventEmitter = EventEmitter;

    var process = new EventEmitter();
    process.platform = "win32";
    process.arch = "x64";
    process.env = {USERNAME: "xuser", HOME: "/", USERPROFILE: "/", APPDATA: "/", LOCALAPPDATA: "/", TEMP: "/", TMP: "/"};
    process.argv = ["/nw.exe", entryPath];
    process.execPath = "/nw.exe";
    process.__dirname = "/";
    process.pid = 1;
    process.version = "v12.0.0";
    process.versions = {node: "12.0.0", nw: "0.44.0", chromium: (navigator.userAgent.match(/Chrome\/([\d.]+)/) || [])[1] || ""};
    process.mainModule = {filename: entryPath};
    process.cwd = function () { return "/"; };
    process.exit = function () { bridge.exit(); };
    process.nextTick = function (callback) {
        var args = Array.prototype.slice.call(arguments, 1);
        Promise.resolve().then(function () { callback.apply(null, args); });
    };
    process.hrtime = function (previous) {
        var now = performance.now(), seconds = Math.floor(now / 1000), nanos = Math.floor((now % 1000) * 1e6);
        if (previous) { seconds -= previous[0]; nanos -= previous[1]; if (nanos < 0) { seconds--; nanos += 1e9; } }
        return [seconds, nanos];
    };
    process.memoryUsage = function () { return {rss: 0, heapTotal: 0, heapUsed: 0, external: 0}; };
    process.stdout = {write: function (s) { console.log(s); return true; }, fd: 1, isTTY: false, columns: 80, on: function () { return this; }};
    process.stderr = {write: function (s) { console.error(s); return true; }, fd: 2, isTTY: false, columns: 80, on: function () { return this; }};
    process.stdin = {fd: 0, isTTY: false, on: function () { return this; }, resume: function () { return this; }, pause: function () { return this; }, setEncoding: function () { return this; }};
    process.title = "nw";
    process.execArgv = [];
    process.exitCode = undefined;
    process.browser = false;
    process.emitWarning = function (warning) { console.warn("Warning: " + (warning && warning.message || warning)); };
    process.umask = function () { return 18; };
    process.getuid = process.getgid = function () { return 1000; };
    process.chdir = function () {};
    process.uptime = function () { return performance.now() / 1000; };
    process.binding = function (name) { throw new Error("No such module: " + name); };
    process.config = {variables: {}};
    process.release = {name: "node"};

    /* ---------- nw ---------- */

    // anything a game asks of the window that has no meaning here does nothing
    function stubObject(base) {
        return new Proxy(base, {
            get: function (target, name) {
                if (name in target) return target[name];
                if (typeof name === "symbol" || name === "then" || name === "toJSON") return undefined;
                return function () { return proxy; };
            }
        });
    }

    var nwWindow = new EventEmitter();
    nwWindow.x = 0; nwWindow.y = 0;
    // the window always fills the screen; games that resize it (strict-mode
    // class code throws on a getter-only property) are ignored
    Object.defineProperty(nwWindow, "width", {get: function () { return window.innerWidth; }, set: function () {}});
    Object.defineProperty(nwWindow, "height", {get: function () { return window.innerHeight; }, set: function () {}});
    nwWindow.title = document.title;
    nwWindow.isFullscreen = true;
    nwWindow.isKioskMode = false;
    nwWindow.window = window;
    nwWindow.menu = null;
    nwWindow.close = function () { bridge.exit(); };
    nwWindow.get = function () { return proxy; };
    var proxy = stubObject(nwWindow);

    var nw = {
        Window: {get: function () { return proxy; }, open: noop},
        App: {
            argv: [], fullArgv: [], dataPath: "/", manifest: {},
            quit: function () { bridge.exit(); },
            closeAllWindows: function () { bridge.exit(); },
            on: noop, clearCache: noop, setCrashDumpDir: noop
        },
        Shell: {
            openExternal: function (url) { window.open(url, "_blank"); },
            openItem: noop, showItemInFolder: noop
        },
        // one screen, the size of the page (games place their window on it)
        Screen: {Init: noop, on: noop, removeListener: noop, screens: [(function () {
            function rect() { return {x: 0, y: 0, width: window.innerWidth, height: window.innerHeight}; }
            var screen = {id: 1, scaleFactor: window.devicePixelRatio || 1, isBuiltIn: true, rotation: 0, touchSupport: 1};
            Object.defineProperty(screen, "bounds", {enumerable: true, get: rect});
            Object.defineProperty(screen, "work_area", {enumerable: true, get: rect});
            return screen;
        })()]},
        Menu: function () { return stubObject({items: [], append: noop, insert: noop, createMacBuiltin: noop}); },
        MenuItem: function (options) { return stubObject(options || {}); },
        Clipboard: {get: function () { return stubObject({get: function () { return ""; }, set: noop, clear: noop}); }},
        Tray: function () { return stubObject({}); }
    };

    try {
        var manifest = bridge.readText("/package.json");
        if (manifest) nw.App.manifest = JSON.parse(manifest.replace(/^﻿/, ""));
    }
    catch (e) {}

    /* ---------- util ---------- */

    function inspect(value, options) {
        var seen = [];
        var depth = options && typeof options.depth === "number" ? options.depth : 2;
        function show(v, level) {
            if (v && typeof v[inspect.custom] === "function") return String(v[inspect.custom](level, options || {}));
            if (typeof v === "string") return level ? JSON.stringify(v) : v;
            if (typeof v === "function") return "[Function: " + (v.name || "anonymous") + "]";
            if (typeof v === "symbol" || typeof v === "bigint") return v.toString();
            if (v === null || typeof v !== "object") return String(v);
            if (v instanceof Error) return v.stack || String(v);
            if (v instanceof Date) return v.toISOString();
            if (v instanceof RegExp) return String(v);
            if (seen.indexOf(v) >= 0) return "[Circular]";
            if (level > depth) return Array.isArray(v) ? "[Array]" : "[Object]";
            seen.push(v);
            var out;
            if (Array.isArray(v)) out = "[ " + v.map(function (x) { return show(x, level + 1); }).join(", ") + " ]";
            else out = "{ " + Object.keys(v).map(function (k) { return k + ": " + show(v[k], level + 1); }).join(", ") + " }";
            seen.pop();
            return out === "[  ]" ? "[]" : out === "{  }" ? "{}" : out;
        }
        return show(value, 0);
    }
    inspect.custom = Symbol.for("nodejs.util.inspect.custom");
    inspect.defaultOptions = {depth: 2, colors: false};
    inspect.colors = {};
    inspect.styles = {};
    function formatWithOptions(options) {
        var args = Array.prototype.slice.call(arguments, 1);
        var first = args[0], rest = 1;
        var out = typeof first === "string" ? first.replace(/%([sdifjoOc%])/g, function (all, kind) {
            if (kind === "%") return "%";
            if (rest >= args.length) return all;
            var v = args[rest++];
            switch (kind) {
                case "s": return typeof v === "string" ? v : inspect(v, options);
                case "d": case "i": return String(kind === "i" ? parseInt(v, 10) : Number(v));
                case "f": return String(parseFloat(v));
                case "j": try { return JSON.stringify(v); } catch (e) { return "[Circular]"; }
                case "c": return "";
                default: return inspect(v, options);
            }
        }) : inspect(first, options);
        for (; rest < args.length; rest++) out += " " + (typeof args[rest] === "string" ? args[rest] : inspect(args[rest], options));
        return out;
    }
    var typeTag = function (v) { return Object.prototype.toString.call(v); };
    var nodeUtil = {
        inherits: function (ctor, superCtor) {
            ctor.super_ = superCtor;
            Object.setPrototypeOf(ctor.prototype, superCtor.prototype);
        },
        format: function () { return formatWithOptions.apply(null, [{}].concat(Array.prototype.slice.call(arguments))); },
        formatWithOptions: formatWithOptions,
        inspect: inspect,
        promisify: function (f) {
            if (f && f[nodeUtilPromisifyCustom]) return f[nodeUtilPromisifyCustom];
            return function () { var self = this, args = Array.prototype.slice.call(arguments); return new Promise(function (res, rej) { f.apply(self, args.concat([function (e, r) { if (e) rej(e); else res(r); }])); }); };
        },
        callbackify: function (f) {
            return function () {
                var args = Array.prototype.slice.call(arguments), callback = args.pop();
                f.apply(this, args).then(function (r) { callback(null, r); }, function (e) { callback(e || new Error("rejected")); });
            };
        },
        deprecate: function (f, message) {
            var warned = false;
            return function () {
                if (!warned) { warned = true; console.warn("DeprecationWarning: " + message); }
                return f.apply(this, arguments);
            };
        },
        debuglog: function () { var log = function () {}; log.enabled = false; return log; },
        isDeepStrictEqual: function (a, b) { try { return JSON.stringify(a) === JSON.stringify(b); } catch (e) { return a === b; } },
        isArray: Array.isArray,
        isBoolean: function (v) { return typeof v === "boolean"; },
        isNull: function (v) { return v === null; },
        isNullOrUndefined: function (v) { return v == null; },
        isNumber: function (v) { return typeof v === "number"; },
        isString: function (v) { return typeof v === "string"; },
        isSymbol: function (v) { return typeof v === "symbol"; },
        isUndefined: function (v) { return v === undefined; },
        isRegExp: function (v) { return typeTag(v) === "[object RegExp]"; },
        isObject: function (v) { return v !== null && typeof v === "object"; },
        isDate: function (v) { return typeTag(v) === "[object Date]"; },
        isError: function (v) { return v instanceof Error || typeTag(v) === "[object Error]"; },
        isFunction: function (v) { return typeof v === "function"; },
        isPrimitive: function (v) { return v === null || (typeof v !== "object" && typeof v !== "function"); },
        isBuffer: function (v) { return v instanceof Buffer; },
        types: {
            isPromise: function (v) { return v instanceof Promise; },
            isRegExp: function (v) { return typeTag(v) === "[object RegExp]"; },
            isDate: function (v) { return typeTag(v) === "[object Date]"; },
            isNativeError: function (v) { return v instanceof Error; },
            isTypedArray: function (v) { return ArrayBuffer.isView(v) && !(v instanceof DataView); },
            isUint8Array: function (v) { return v instanceof Uint8Array; },
            isArrayBuffer: function (v) { return v instanceof ArrayBuffer; },
            isAnyArrayBuffer: function (v) { return v instanceof ArrayBuffer || (typeof SharedArrayBuffer !== "undefined" && v instanceof SharedArrayBuffer); },
            isMap: function (v) { return v instanceof Map; },
            isSet: function (v) { return v instanceof Set; },
            isAsyncFunction: function (v) { return typeTag(v) === "[object AsyncFunction]"; },
            isGeneratorFunction: function (v) { return /GeneratorFunction\]$/.test(typeTag(v)); }
        },
        TextEncoder: TextEncoder, TextDecoder: TextDecoder
    };
    var nodeUtilPromisifyCustom = Symbol.for("nodejs.util.promisify.custom");
    nodeUtil.promisify.custom = nodeUtilPromisifyCustom;

    /* ---------- require ---------- */

    var modules = {
        fs: fs, path: path, os: os, events: EventEmitter, buffer: {Buffer: Buffer},
        "nw.gui": nw,
        util: nodeUtil,
        child_process: {
            exec: function () { var cb = arguments[arguments.length - 1]; if (typeof cb === "function") setTimeout(function () { cb(new Error("not supported")); }, 0); },
            execSync: function () { throw new Error("child_process is not supported"); },
            spawn: function () { return stubObject(new EventEmitter()); }
        }
    };
    modules["fs/promises"] = fs.promises;
    modules["path/posix"] = modules["path/win32"] = path;

    // fs-extra: games bundle it in node_modules for update patches, and some
    // load it at start whether or not there is a patch
    var fse = Object.create(fs);
    fse.pathExistsSync = fs.existsSync;
    fse.ensureDirSync = fse.mkdirsSync = fse.mkdirpSync = function (p) {
        if (!fs.existsSync(p)) fs.mkdirSync(p, {recursive: true});
    };
    fse.removeSync = function (p) {
        if (fs.existsSync(p)) fs.rmSync(p, {recursive: true, force: true});
    };
    fse.emptyDirSync = function (p) {
        if (!fs.existsSync(p)) return fse.ensureDirSync(p);
        fs.readdirSync(p).forEach(function (name) { fse.removeSync(path.join(p, name)); });
    };
    fse.copySync = function (from, to) {
        if (fs.statSync(from).isDirectory()) {
            fse.ensureDirSync(to);
            fs.readdirSync(from).forEach(function (name) { fse.copySync(path.join(from, name), path.join(to, name)); });
        }
        else {
            fse.ensureDirSync(path.dirname(to));
            fs.writeFileSync(to, fs.readFileSync(from));
        }
    };
    fse.moveSync = function (from, to) {
        fse.copySync(from, to);
        fse.removeSync(from);
    };
    fse.outputFileSync = function (p, data, options) {
        fse.ensureDirSync(path.dirname(p));
        fs.writeFileSync(p, data, options);
    };
    fse.readJsonSync = fse.readJSONSync = function (p) { return JSON.parse(fs.readFileSync(p, "utf8")); };
    fse.writeJsonSync = fse.writeJSONSync = function (p, data) { fs.writeFileSync(p, JSON.stringify(data)); };
    fse.outputJsonSync = function (p, data) { fse.outputFileSync(p, JSON.stringify(data)); };
    modules["fs-extra"] = fse;

    // update patches / studio packaging modules: not supported, but loading them in preload.js must work
    modules["adm-zip"] = function () { throw new Error("adm-zip is not supported"); };
    modules["asar"] = looseObject({});
    modules["csv-parse"] = looseObject({});
    modules["csv-stringify"] = looseObject({});
    modules["node:fs"] = fs; modules["node:path"] = path; modules["node:os"] = os;

    // Node built-ins that npm packages load at start. Nothing here reaches the
    // network: requests fail with an error event, as when offline.
    function inheritFrom(ctor, base) {
        Object.setPrototypeOf(ctor.prototype, base.prototype);
        Object.setPrototypeOf(ctor, base);
        return ctor;
    }
    function Stream() { EventEmitter.call(this); }
    inheritFrom(Stream, EventEmitter);
    Stream.prototype.pipe = function (dest) {
        this.on("data", function (chunk) { dest.write(chunk); });
        this.on("end", function () { if (dest.end) dest.end(); });
        return dest;
    };
    function Readable(options) { Stream.call(this); this.readable = true; this._readableState = {objectMode: !!(options && options.objectMode)}; }
    inheritFrom(Readable, Stream);
    Readable.prototype.push = function (chunk) {
        var self = this;
        process.nextTick(function () { if (chunk === null) self.emit("end"); else self.emit("data", chunk); });
        return true;
    };
    Readable.prototype.read = function () { return null; };
    Readable.prototype.pause = Readable.prototype.resume = Readable.prototype.setEncoding = function () { return this; };
    Readable.prototype.destroy = function (error) { if (error) this.emit("error", error); this.emit("close"); return this; };
    Readable.from = function (items) {
        var stream = new Readable();
        process.nextTick(function () { Array.from(items).forEach(function (item) { stream.emit("data", item); }); stream.emit("end"); });
        return stream;
    };
    function Writable(options) { Stream.call(this); this.writable = true; this._writeOptions = options || {}; }
    inheritFrom(Writable, Stream);
    Writable.prototype.write = function (chunk, encoding, callback) {
        var self = this, done = typeof encoding === "function" ? encoding : callback;
        var write = this._write || this._writeOptions.write;
        if (write) write.call(this, chunk, typeof encoding === "string" ? encoding : "buffer", function (error) { if (error) self.emit("error", error); if (done) done(error); });
        else if (done) process.nextTick(done);
        return true;
    };
    Writable.prototype.end = function (chunk, encoding, callback) {
        var self = this;
        if (typeof chunk === "function") { callback = chunk; chunk = null; }
        if (chunk != null) this.write(chunk, encoding);
        var finish = function () { self.emit("finish"); self.emit("close"); if (typeof callback === "function") callback(); };
        if (this._final) this._final(function () { finish(); }); else process.nextTick(finish);
        return this;
    };
    Writable.prototype.destroy = Readable.prototype.destroy;
    Writable.prototype.cork = Writable.prototype.uncork = Writable.prototype.setDefaultEncoding = function () { return this; };
    function Duplex(options) { Readable.call(this, options); Writable.call(this, options); }
    inheritFrom(Duplex, Readable);
    ["write", "end", "cork", "uncork", "setDefaultEncoding"].forEach(function (name) { Duplex.prototype[name] = Writable.prototype[name]; });
    function Transform(options) { Duplex.call(this, options); if (options && options.transform) this._transform = options.transform; }
    inheritFrom(Transform, Duplex);
    Transform.prototype._write = function (chunk, encoding, callback) {
        var self = this;
        if (!this._transform) { this.push(chunk); callback(); return; }
        this._transform(chunk, encoding, function (error, data) { if (data != null) self.push(data); callback(error); });
    };
    Transform.prototype._final = function (callback) {
        var self = this;
        var end = function () { self.push(null); callback(); };
        if (this._flush) this._flush(function (error, data) { if (data != null) self.push(data); end(); }); else end();
    };
    function PassThrough(options) { Transform.call(this, options); }
    inheritFrom(PassThrough, Transform);
    Stream.Stream = Stream; Stream.Readable = Readable; Stream.Writable = Writable;
    Stream.Duplex = Duplex; Stream.Transform = Transform; Stream.PassThrough = PassThrough;
    Stream.pipeline = function () {
        var streams = Array.prototype.slice.call(arguments), callback = typeof streams[streams.length - 1] === "function" ? streams.pop() : null;
        for (var i = 0; i < streams.length - 1; i++) streams[i].pipe(streams[i + 1]);
        if (callback) streams[streams.length - 1].on("finish", function () { callback(); }).on("error", callback);
        return streams[streams.length - 1];
    };
    Stream.finished = function (stream, callback) { stream.on("end", function () { callback(); }).on("finish", function () { callback(); }).on("error", callback); };
    modules.stream = Stream;

    function offlineRequest() {
        var request = new EventEmitter();
        request.write = function () { return true; };
        request.end = request.abort = request.destroy = function () {
            if (!request._failed) {
                request._failed = true;
                process.nextTick(function () {
                    var error = new Error("getaddrinfo ENOTFOUND (no network in this runtime)");
                    error.code = "ENOTFOUND";
                    request.emit("error", error);
                });
            }
            return request;
        };
        request.setHeader = request.removeHeader = request.setTimeout = request.setNoDelay = request.setSocketKeepAlive = function () { return request; };
        request.getHeader = function () { return undefined; };
        return request;
    }
    function Agent(options) { EventEmitter.call(this); this.options = options || {}; }
    inheritFrom(Agent, EventEmitter);
    Agent.prototype.destroy = function () {};
    var httpModule = {
        Agent: Agent, globalAgent: new Agent(),
        STATUS_CODES: {200: "OK", 301: "Moved Permanently", 302: "Found", 304: "Not Modified", 400: "Bad Request", 401: "Unauthorized", 403: "Forbidden", 404: "Not Found", 500: "Internal Server Error"},
        METHODS: ["DELETE", "GET", "HEAD", "OPTIONS", "PATCH", "POST", "PUT"],
        request: function () { return offlineRequest(); },
        get: function () { var request = offlineRequest(); request.end(); return request; },
        createServer: function () { var server = new EventEmitter(); server.listen = server.close = function () { return server; }; return server; },
        IncomingMessage: Readable, ClientRequest: Writable, OutgoingMessage: Writable, ServerResponse: Writable
    };
    modules.http = httpModule;
    modules.https = Object.assign({}, httpModule, {Agent: Agent, globalAgent: new Agent()});
    function Socket() { Duplex.call(this); }
    inheritFrom(Socket, Duplex);
    Socket.prototype.connect = function () { var self = this; process.nextTick(function () { self.emit("error", new Error("no network in this runtime")); }); return this; };
    Socket.prototype.setTimeout = Socket.prototype.setNoDelay = Socket.prototype.setKeepAlive = Socket.prototype.ref = Socket.prototype.unref = function () { return this; };
    var isIPv4 = function (s) { return /^(\d{1,3}\.){3}\d{1,3}$/.test(String(s)); };
    var isIPv6 = function (s) { return String(s).indexOf(":") >= 0 && /^[0-9a-f:.]+$/i.test(String(s)); };
    modules.net = {
        Socket: Socket, Stream: Socket,
        connect: function () { return new Socket().connect(); },
        createConnection: function () { return new Socket().connect(); },
        createServer: httpModule.createServer,
        isIP: function (s) { return isIPv4(s) ? 4 : isIPv6(s) ? 6 : 0; }, isIPv4: isIPv4, isIPv6: isIPv6
    };
    modules.tls = {TLSSocket: Socket, connect: modules.net.connect, createSecureContext: function () { return {}; }, DEFAULT_MIN_VERSION: "TLSv1.2"};
    modules.tty = {isatty: function () { return false; }, ReadStream: Readable, WriteStream: Writable};

    // zlib through the pako that RPG Maker MZ games load, when it is there
    function zlibCall(name) {
        var method = {deflateSync: "deflate", inflateSync: "inflate", gzipSync: "gzip", gunzipSync: "ungzip",
                      deflateRawSync: "deflateRaw", inflateRawSync: "inflateRaw", unzipSync: "inflate"}[name];
        return function (data) {
            if (!window.pako || !window.pako[method]) throw new Error("zlib." + name + " is not supported");
            var bytes = typeof data === "string" ? new TextEncoder().encode(data) : new Uint8Array(data.buffer || data, data.byteOffset || 0, data.byteLength);
            if (name === "unzipSync" && bytes[0] === 0x1f && bytes[1] === 0x8b) method = "ungzip";
            return Buffer.from(window.pako[method](bytes));
        };
    }
    var zlib = {constants: {}};
    ["deflateSync", "inflateSync", "gzipSync", "gunzipSync", "deflateRawSync", "inflateRawSync", "unzipSync"].forEach(function (name) {
        var sync = zlibCall(name);
        zlib[name] = sync;
        zlib[name.replace(/Sync$/, "")] = function (data, options, callback) {
            if (typeof options === "function") callback = options;
            var result, error = null;
            try { result = sync(data); } catch (e) { error = e; }
            process.nextTick(function () { callback(error, result); });
        };
    });
    ["createGzip", "createGunzip", "createDeflate", "createInflate", "createUnzip", "createDeflateRaw", "createInflateRaw"].forEach(function (name) {
        zlib[name] = function () { return new PassThrough(); };
    });
    modules.zlib = zlib;

    function AssertionError(options) {
        var error = new Error(options && options.message || "Assertion failed");
        Object.setPrototypeOf(error, AssertionError.prototype);
        error.code = "ERR_ASSERTION";
        return error;
    }
    AssertionError.prototype = Object.create(Error.prototype, {constructor: {value: AssertionError}, name: {value: "AssertionError"}});
    function assert(value, message) { if (!value) throw new AssertionError({message: message}); }
    var sameJson = function (a, b) { try { return JSON.stringify(a) === JSON.stringify(b); } catch (e) { return a === b; } };
    assert.ok = assert;
    assert.equal = function (a, b, message) { assert(a == b, message || a + " == " + b); };
    assert.notEqual = function (a, b, message) { assert(a != b, message || a + " != " + b); };
    assert.strictEqual = function (a, b, message) { assert(a === b, message || a + " === " + b); };
    assert.notStrictEqual = function (a, b, message) { assert(a !== b, message || a + " !== " + b); };
    assert.deepEqual = assert.deepStrictEqual = function (a, b, message) { assert(sameJson(a, b), message); };
    assert.notDeepEqual = assert.notDeepStrictEqual = function (a, b, message) { assert(!sameJson(a, b), message); };
    assert.fail = function (message) { throw new AssertionError({message: message}); };
    assert.throws = function (block, expected, message) {
        try { block(); } catch (e) { return; }
        throw new AssertionError({message: message || "Missing expected exception"});
    };
    assert.AssertionError = AssertionError;
    assert.strict = assert;
    modules.assert = assert;
    modules["crypto"] = nodeCrypto; modules["node:crypto"] = nodeCrypto;

    // Minimal electron shim for TyranoScript Ver5 games packaged in Electron
    // (tyrano/libs.js calls require("electron").remote.app.getAppPath() for saves)
    var basicElectronApp = looseObject({
        isPackaged: true,
        getName: function () { return (nw.App.manifest && (nw.App.manifest.productName || nw.App.manifest.name)) || document.title; },
        getVersion: function () { return (nw.App.manifest && nw.App.manifest.version) || "1.0.0"; },
        getAppPath: function () { return "/"; },
        getPath: function (name) { return name === "exe" ? "/game.exe" : "/"; },
        getLocale: function () { return navigator.language || "en-US"; },
        quit: function () { bridge.exit(); },
        exit: function () { bridge.exit(); }
    });
    var basicElectronRemote = looseObject({
        app: basicElectronApp,
        getCurrentWindow: function () { return proxy; },
        dialog: looseObject({
            showMessageBox: function () { return Promise.resolve({response: 0, checkboxChecked: false}); },
            showMessageBoxSync: function () { return 0; },
            showErrorBox: function (title, content) { console.error(title + ": " + content); }
        }),
        shell: looseObject({openExternal: function (url) { window.open(url, "_blank"); return Promise.resolve(); }})
    });
    modules["electron"] = looseObject({
        app: basicElectronApp,
        remote: basicElectronRemote,
        shell: basicElectronRemote.shell,
        ipcRenderer: looseObject(new EventEmitter())
    });

    // Steam / Greenworks / Steam4C2 native addons: return an offline stub so
    // Construct 2/3, RPG Maker, and NW.js Steam games don't crash on boot.
    var steamStub = looseObject(Object.assign(new EventEmitter(), {
        _steam_events: {},
        initAPI: function () { return false; },
        init: function () { return false; },
        isSteamRunning: function () { return false; },
        isCloudEnabled: function () { return false; },
        isCloudEnabledForUser: function () { return false; },
        isLowViolence: function () { return false; },
        IsLowViolence: function () { return false; },
        isGameOverlayEnabled: function () { return false; },
        isSubscribedApp: function () { return false; },
        getNumberOfAchievements: function () { return 0; },
        getAchievementNames: function () { return []; },
        getFriendsByStID: function () { return []; },
        getSteamId: function () {
            return {steamId: "0", screenName: "Player", isValid: function () { return false; }};
        }
    }));

    // koffi loads native .dll files (Steam wrappers); there are none here.
    // Every foreign function answers like Steam not running: false, 0, "".
    function koffiDefault(type) {
        type = String(type || "").replace(/\s+/g, " ").trim().toLowerCase();
        if (type === "void") return undefined;
        if (type === "bool") return false;
        if (/char ?\*|str|string/.test(type)) return "";
        if (/\*/.test(type)) return null;
        if (/64/.test(type)) return 0;
        return 0;
    }
    function koffiFunc(signature, result) {
        var type = result;
        if (type === undefined) {
            var match = /^\s*(.*?)\s*[A-Za-z_]\w*\s*\(/.exec(String(signature));
            type = match ? match[1] : "int";
        }
        var value = koffiDefault(typeof type === "string" ? type : "int");
        var fn = function () { return value; };
        fn.async = function () {
            var callback = arguments[arguments.length - 1];
            if (typeof callback === "function") setTimeout(function () { callback(null, value); }, 0);
        };
        return fn;
    }
    var koffiType = function (name) { return looseObject({name: String(name || "")}); };
    var koffiStub = looseObject({
        load: function () {
            return looseObject({
                func: function (signature, result) { return koffiFunc(signature, typeof result === "string" ? result : undefined); },
                symbol: function () { return null; },
                unload: function () {}
            });
        },
        func: function (signature, result) { return koffiFunc(signature, typeof result === "string" ? result : undefined); },
        struct: koffiType, pack: koffiType, union: koffiType, opaque: koffiType, pointer: koffiType,
        array: koffiType, alias: koffiType, proto: koffiType, callback: koffiType, types: {},
        out: function (t) { return t; }, inout: function (t) { return t; },
        register: function () { return null; }, unregister: function () {},
        sizeof: function () { return 8; }, alignof: function () { return 8; },
        decode: function () { return null; }, encode: function () {}, address: function () { return 0; },
        as: function (v) { return v; }, free: function () {}, alloc: function () { return null; },
        config: function () { return {}; }, version: "0.0.0-stub"
    });
    modules.koffi = koffiStub;

    function require(name) {
        if (Object.prototype.hasOwnProperty.call(modules, name)) return modules[name];
        // node:fs, node:path/posix...
        if (/^node:/.test(name) && Object.prototype.hasOwnProperty.call(modules, name.slice(5))) return modules[name.slice(5)];
        // UMD plugins ask for the page's jQuery
        if (name === "jquery" && window.jQuery) return window.jQuery;
        var modBase = normalizeSlashes(String(name)).replace(/.*\//, "").replace(/\.(js|cjs|node)$/i, "").toLowerCase();
        if (/^(greenworks|steam4c2|steamworks)([-_.].*)?$/.test(modBase)) {
            return steamStub;
        }
        // a package the game ships in its own node_modules (NW.js resolves
        // the page's require from the game folder)
        // a file of the game: require("/www/js/x.js"), require("./data.json")
        var request = normalizeSlashes(String(name));
        if (/^\.{0,2}\//.test(request) || request === "." || request === "..") {
            return loadModule(toPath(request), pageModules, require);
        }
        var packageDir = findPackageDir("/", String(name));
        if (packageDir) return loadModule(packageDir, pageModules, require);
        var error = new Error("Cannot find module '" + name + "'");
        error.code = "MODULE_NOT_FOUND";
        throw error;
    }
    require.resolve = function (name) { return name; };
    require.cache = {};
    // Leave require.main undefined in browser <script> context (matching real NW.js):
    // scripts with `if (typeof require !== 'undefined' && typeof require.main !== 'undefined' && require.main === module)`
    // otherwise throw ReferenceError: module is not defined.
    nw.require = require;

    /* ---------- on-screen gamepad ---------- */

    // the app's on-screen controls appear as a standard gamepad next to real ones
    var virtualPad = null;
    var realGetGamepads = navigator.getGamepads ? navigator.getGamepads.bind(navigator) : function () { return []; };

    Object.defineProperty(navigator, "getGamepads", {
        configurable: true,
        value: function () {
            var pads = Array.prototype.slice.call(realGetGamepads() || []);
            if (virtualPad) {
                if (pads[virtualPad.index] && pads[virtualPad.index] !== virtualPad) {
                    var free = 0;
                    while (pads[free]) free++;
                    virtualPad.index = free;
                }
                while (pads.length < virtualPad.index) pads.push(null);
                pads[virtualPad.index] = virtualPad;
            }
            return pads;
        }
    });

    // a game may run in a frame of a loader page; it gets the same input
    function forEachFrame(callback) {
        for (var i = 0; i < window.frames.length; i++) {
            try { callback(window.frames[i]); }
            catch (e) {}
        }
    }

    window.__winlatorPad = function (buttons, axes) {
        forEachFrame(function (frame) { if (frame.__winlatorPad) frame.__winlatorPad(buttons, axes); });
        if (!virtualPad) {
            var pads = Array.prototype.slice.call(realGetGamepads() || []), index = 0;
            while (pads[index]) index++;
            virtualPad = {
                id: "Winlator on-screen gamepad (STANDARD GAMEPAD)",
                index: index, connected: true, mapping: "standard", timestamp: 0,
                buttons: buttons.map(function () { return {pressed: false, touched: false, value: 0}; }),
                axes: [0, 0, 0, 0], vibrationActuator: null
            };
            var event = new Event("gamepadconnected");
            event.gamepad = virtualPad;
            window.dispatchEvent(event);
        }
        for (var i = 0; i < buttons.length; i++) {
            var button = virtualPad.buttons[i];
            button.value = buttons[i];
            button.pressed = button.touched = buttons[i] > 0.5;
        }
        for (var j = 0; j < axes.length; j++) virtualPad.axes[j] = axes[j];
        virtualPad.timestamp = performance.now();
    };

    /* ---------- fullscreen (stretch to the screen) ---------- */

    // The game already fills the screen, but WebView turns down requestFullscreen
    // (we show no custom view), and games that offer a "Full screen" setting then
    // fail or show an error. Grant it: track the element and send the events.
    (function () {
        var fullscreenElement = null;
        function changed(element) {
            setTimeout(function () {
                ["fullscreenchange", "webkitfullscreenchange"].forEach(function (type) {
                    var target = element && element.isConnected ? element : document;
                    target.dispatchEvent(new Event(type, {bubbles: true}));
                });
                window.dispatchEvent(new Event("resize"));
            }, 0);
        }
        function request() {
            if (fullscreenElement !== this) {
                fullscreenElement = this;
                changed(this);
            }
            return Promise.resolve();
        }
        function exit() {
            var element = fullscreenElement;
            if (element) {
                fullscreenElement = null;
                changed(element);
            }
            return Promise.resolve();
        }
        try {
            Element.prototype.requestFullscreen = Element.prototype.webkitRequestFullscreen =
                Element.prototype.webkitRequestFullScreen = request;
            Document.prototype.exitFullscreen = Document.prototype.webkitExitFullscreen =
                Document.prototype.webkitCancelFullScreen = exit;
            var getters = {
                fullscreenElement: function () { return fullscreenElement; },
                webkitFullscreenElement: function () { return fullscreenElement; },
                webkitCurrentFullScreenElement: function () { return fullscreenElement; },
                fullscreen: function () { return !!fullscreenElement; },
                webkitIsFullScreen: function () { return !!fullscreenElement; },
                fullscreenEnabled: function () { return true; },
                webkitFullscreenEnabled: function () { return true; }
            };
            Object.keys(getters).forEach(function (name) {
                Object.defineProperty(Document.prototype, name, {get: getters[name], configurable: true});
            });
        }
        catch (e) {}
    })();

    // RPG Maker maps touches with offsetLeft and one scale for both axes; once
    // stretched, that is off. Map with the canvas' real rectangle instead.
    function patchGraphics() {
        var G = window.Graphics;
        if (!G || typeof G.pageToCanvasX !== "function" || !("_canvas" in G)) return false;
        if (G.__winlatorPatched) return true;
        G.__winlatorPatched = true;
        G.pageToCanvasX = function (x) {
            var canvas = this._canvas;
            if (!canvas) return 0;
            var rect = canvas.getBoundingClientRect();
            return rect.width ? Math.round((x - rect.left) * this._width / rect.width) : 0;
        };
        G.pageToCanvasY = function (y) {
            var canvas = this._canvas;
            if (!canvas) return 0;
            var rect = canvas.getBoundingClientRect();
            return rect.height ? Math.round((y - rect.top) * this._height / rect.height) : 0;
        };
        return true;
    }

    var stretchCss = "canvas, video { position: absolute !important; left: 0 !important; top: 0 !important;" +
        " right: 0 !important; bottom: 0 !important; width: 100vw !important; height: 100vh !important;" +
        " max-width: none !important; max-height: none !important; margin: 0 !important; }";

    // old TyranoScript scales its screen to fit but pins it to the top left,
    // leaving the spare width as a black band on the right: center it, or
    // fill the screen when stretching
    var stretched = false;

    function patchTyrano() {
        var T = window.tyrano;
        if (!T || !T.base || typeof T.base.fitBaseSize !== "function") return false;
        if (T.base.__winlatorPatched) return true;
        T.base.__winlatorPatched = true;
        // a tap must not turn into a scroll of the page
        var noScroll = document.createElement("style");
        noScroll.textContent = "html, body { touch-action: none; overscroll-behavior: none; }";
        (document.head || document.documentElement).appendChild(noScroll);
        var fitBaseSize = T.base.fitBaseSize;
        T.base.fitBaseSize = function () {
            var config = this.tyrano && this.tyrano.kag && this.tyrano.kag.config;
            var ratio = config ? config.ScreenRatio : undefined;
            if (config && stretched) config.ScreenRatio = "fit";
            var base = document.querySelector(".tyrano_base");
            if (base) base.style.left = base.style.top = "";
            var result = fitBaseSize.apply(this, arguments);
            if (config) config.ScreenRatio = ratio;
            if (base) {
                var rect = base.getBoundingClientRect();
                // newer versions center it themselves
                if (rect.left < 1 && rect.width < window.innerWidth - 1) base.style.left = Math.floor((window.innerWidth - rect.width) / 2) + "px";
                if (rect.top < 1 && rect.height < window.innerHeight - 1) base.style.top = Math.floor((window.innerHeight - rect.height) / 2) + "px";
            }
            return result;
        };
        window.dispatchEvent(new Event("resize"));
        return true;
    }

    // A page that lays out a fixed-size screen (say 1920x1080) and scales it
    // to the window with a transform. When it sits in a flex body and has
    // overflow: hidden, a window narrower than the screen shrinks the box
    // itself (min-width becomes 0) before the page scales it: the game shows
    // as a squeezed, small picture. Keep its size, as on a big monitor; and
    // when stretching, scale it to the whole screen instead.
    var fixedScreen = null, fixedScreenChecked = false;

    function pxSize(style) {
        var w = /^(\d+(?:\.\d+)?)px$/.exec(style.width || ""), h = /^(\d+(?:\.\d+)?)px$/.exec(style.height || "");
        return w && h ? {width: parseFloat(w[1]), height: parseFloat(h[1])} : null;
    }

    function specifiedSize(element) {
        var size = pxSize(element.style);
        if (size) return size;
        for (var i = 0; i < document.styleSheets.length; i++) {
            var rules;
            try { rules = document.styleSheets[i].cssRules; } catch (e) { continue; }
            for (var j = 0; rules && j < rules.length; j++) {
                var rule = rules[j];
                if (rule.type !== 1 || !rule.selectorText) continue;
                var ruleSize = pxSize(rule.style);
                try { if (ruleSize && element.matches(rule.selectorText)) size = ruleSize; } catch (e) {}
            }
        }
        return size;
    }

    function findFixedScreen() {
        var body = document.body;
        if (!body || getComputedStyle(body).display.indexOf("flex") < 0) return null;
        for (var i = 0; i < body.children.length; i++) {
            var child = body.children[i];
            if (/^(SCRIPT|STYLE|LINK|TEMPLATE)$/.test(child.tagName)) continue;
            var size = specifiedSize(child);
            if (size && size.width >= 640 && size.height >= 360) return {element: child, width: size.width, height: size.height};
        }
        return null;
    }

    function updateFixedScreen() {
        if (!fixedScreenChecked && document.readyState !== "loading") {
            fixedScreenChecked = true;
            fixedScreen = findFixedScreen();
            if (fixedScreen) {
                fixedScreen.element.style.flexShrink = "0";
                fixedScreen.element.setAttribute("data-winlator-screen", "");
            }
        }
        if (!fixedScreen) return;
        var style = document.getElementById("__winlatorScreen");
        if (!stretched) {
            if (style) style.remove();
            return;
        }
        if (!style) {
            style = document.createElement("style");
            style.id = "__winlatorScreen";
            (document.head || document.documentElement).appendChild(style);
        }
        style.textContent = "[data-winlator-screen] { transform: scale(" + (window.innerWidth / fixedScreen.width) + ", " +
            (window.innerHeight / fixedScreen.height) + ") !important; transform-origin: center center !important; }";
    }

    window.addEventListener("resize", updateFixedScreen);
    window.addEventListener("load", function () {
        updateFixedScreen();
        if (fixedScreen) window.dispatchEvent(new Event("resize"));
    });

    window.__winlatorStretch = function (on) {
        forEachFrame(function (frame) { if (frame.__winlatorStretch) frame.__winlatorStretch(on); });
        stretched = !!on;
        updateFixedScreen();
        var style = document.getElementById("__winlatorStretch");
        if (fixedScreen) {
            // the screen is stretched as a whole; its videos stay in place
            if (style) style.remove();
        }
        else if (on && !style) {
            style = document.createElement("style");
            style.id = "__winlatorStretch";
            style.textContent = stretchCss;
            (document.head || document.documentElement).appendChild(style);
        }
        else if (!on && style) style.remove();
        window.dispatchEvent(new Event("resize"));
    };

    // TyranoScript's [preload] waits for each file to load before the next
    // tag, even without wait="true". TyranoBuilder games put hundreds of
    // them at the start of a scene: read from a PC disk that is quick, here
    // every big picture goes through the WebView first and the game sits on
    // a black screen for minutes. Without wait="true" the files now load in
    // the background, a few at a time, and the scene goes on (the tags that
    // show a picture wait for it themselves).
    var preloadQueue = [], preloadActive = 0;

    function runPreloads() {
        while (preloadActive < 3 && preloadQueue.length) {
            var item = preloadQueue.shift();
            preloadActive++;
            try {
                item.kag.preload(item.src, function () {
                    preloadActive--;
                    setTimeout(runPreloads, 0);
                });
            } catch (e) {
                preloadActive--;
            }
        }
    }

    function patchTyranoPreload() {
        var kagPlugin = window.tyrano && window.tyrano.plugin && window.tyrano.plugin.kag;
        var tag = kagPlugin && kagPlugin.tag && kagPlugin.tag.preload;
        if (!tag || typeof tag.start !== "function") return false;
        if (tag.__winlatorPatched) return true;
        tag.__winlatorPatched = true;
        var start = tag.start;
        tag.start = function (pm) {
            if (!pm || String(pm.wait) === "true" || !this.kag || typeof this.kag.preload !== "function") return start.apply(this, arguments);
            var kag = this.kag;
            var list = typeof pm.storage === "object" && pm.storage && pm.storage.length > 0 ? Array.prototype.slice.call(pm.storage) : [pm.storage];
            list.forEach(function (src) { if (src) preloadQueue.push({kag: kag, src: src}); });
            runPreloads();
            this.kag.ftag.nextOrder();
        };
        return true;
    }

    // A long [iscript] or [html] block is one text tag per line, and each
    // calls nextOrder from inside the one before: a block of a thousand lines
    // overflows the WebView's stack (NW.js/Electron on a PC have more). Past
    // a depth, queue the call; the outermost nextOrder runs it once the
    // stack has unwound.
    function trampolineNextOrder(ftag) {
        if (!ftag || typeof ftag.nextOrder !== "function" || ftag.nextOrder.__winlatorTrampoline) return;
        var real = ftag.nextOrder, depth = 0, queued = [];
        var nextOrder = function () {
            if (depth >= 64) { queued.push([this, arguments]); return; }
            depth++;
            var result;
            try { result = real.apply(this, arguments); }
            finally { depth--; }
            while (depth === 0 && queued.length) {
                var call = queued.shift();
                depth++;
                try { real.apply(call[0], call[1]); }
                finally { depth--; }
            }
            return result;
        };
        nextOrder.__winlatorTrampoline = true;
        ftag.nextOrder = nextOrder;
    }

    function patchTyranoNextOrder() {
        var kagPlugin = window.tyrano && window.tyrano.plugin && window.tyrano.plugin.kag;
        if (!kagPlugin || !kagPlugin.ftag) return false;
        trampolineNextOrder(kagPlugin.ftag);
        // the running engine's own copy, if it has one
        var running = window.TYRANO && window.TYRANO.kag && window.TYRANO.kag.ftag;
        if (running && Object.prototype.hasOwnProperty.call(running, "nextOrder")) trampolineNextOrder(running);
        return true;
    }

    // right after kag.tag.js has run, before the first scenario
    document.addEventListener("load", function (event) {
        if (event.target && event.target.tagName === "SCRIPT") patchTyranoNextOrder();
    }, true);

    var preloadTries = 0, preloadDone = false, nextOrderDone = false;
    var preloadTimer = setInterval(function () {
        preloadDone = preloadDone || patchTyranoPreload();
        nextOrderDone = nextOrderDone || patchTyranoNextOrder();
        if ((preloadDone && nextOrderDone) || ++preloadTries > 300) clearInterval(preloadTimer);
    }, 200);

    // the engine is loaded after this shim; patch it as soon as it exists
    var patchTries = 0;
    var patchTimer = setInterval(function () {
        if (patchGraphics() || patchTyrano() || ++patchTries > 120) clearInterval(patchTimer);
    }, 500);

    /* ---------- touch as on a desktop ---------- */

    // TyranoScript calls preventDefault on touchstart over its click layer,
    // and a touch browser then never turns the tap into a click. The game
    // was built for NW.js on Windows, which sends it mouse events only:
    // keep touches away from it and let the browser make the clicks.
    function isTyrano() {
        return !!(window.tyrano && window.tyrano.plugin);
    }

    ["touchstart", "touchmove", "touchend", "touchcancel"].forEach(function (type) {
        window.addEventListener(type, function (event) {
            if (isTyrano()) event.stopImmediatePropagation();
        }, {capture: true, passive: true});
    });

    // the first taps of a game: what is under the finger, whether the game
    // cancels the touch and whether a click follows, for games that ignore taps
    (function () {
        var taps = 0, clicks = 0, downs = 0;
        function describe(el) {
            var parts = [];
            for (var i = 0; el && el.tagName && i < 4; i++, el = el.parentElement) {
                parts.push(el.tagName.toLowerCase() + (el.id ? "#" + el.id : "") +
                    (typeof el.className === "string" && el.className ? "." + el.className.trim().split(/\s+/).slice(0, 2).join(".") : ""));
            }
            return parts.join(" < ");
        }
        window.addEventListener("pointerdown", function (event) {
            if (taps >= 6) return;
            taps++;
            var n = taps, x = Math.round(event.clientX), y = Math.round(event.clientY), kind = event.pointerType;
            setTimeout(function () {
                console.log("Winlator tap " + n + " (" + kind + ") at " + x + "," + y + " on " + describe(event.target) +
                    (event.defaultPrevented ? " (cancelled by the game)" : ""));
            }, 0);
        }, true);
        window.addEventListener("mousedown", function (event) {
            if (downs >= 6) return;
            downs++;
            console.log("Winlator mousedown " + downs + (event.isTrusted ? "" : " (made by the runtime)") + " on " + describe(event.target));
        }, true);
        window.addEventListener("click", function (event) {
            if (clicks >= 6) return;
            clicks++;
            console.log("Winlator click " + clicks + " on " + describe(event.target) + (event.defaultPrevented ? " (cancelled)" : ""));
        });
    })();

    /* ---------- touch on desktop pages ---------- */

    // Android flashes a highlight over whatever is tapped; desktop browsers don't
    var noHighlight = document.createElement("style");
    noHighlight.textContent = "* { -webkit-tap-highlight-color: rgba(0, 0, 0, 0); }";
    (document.head || document.documentElement).appendChild(noHighlight);

    // A touch makes mousedown and mouseup only after the finger lifts, so a
    // desktop game that acts while the button is held (fast forward) never
    // sees it held. For Electron games, send the mouse events as the finger
    // goes down, moves and lifts, and drop the browser's late ones.
    function fakeMouse(type, pointer, buttons) {
        var target = pointer.target && pointer.target.isConnected ? pointer.target : document.elementFromPoint(pointer.clientX, pointer.clientY);
        if (!target) return;
        target.dispatchEvent(new MouseEvent(type, {
            bubbles: true, cancelable: true, view: window, detail: type === "mousemove" ? 0 : 1,
            clientX: pointer.clientX, clientY: pointer.clientY, screenX: pointer.screenX, screenY: pointer.screenY,
            button: 0, buttons: buttons
        }));
    }

    if (electronMain) {
        var touchDown = false;
        // seen first (the game may stop the pointer event), sent after the
        // game's pointer handlers, as a browser does
        window.addEventListener("pointerdown", function (event) {
            if (isTyrano() || event.pointerType === "mouse" || !event.isPrimary) return;
            touchDown = true;
            setTimeout(function () { fakeMouse("mousedown", event, 1); }, 0);
        }, true);
        window.addEventListener("pointermove", function (event) {
            if (!isTyrano() && event.pointerType !== "mouse" && event.isPrimary && touchDown) setTimeout(function () { fakeMouse("mousemove", event, 1); }, 0);
        }, true);
        ["pointerup", "pointercancel"].forEach(function (type) {
            window.addEventListener(type, function (event) {
                if (isTyrano() || event.pointerType === "mouse" || !event.isPrimary || !touchDown) return;
                touchDown = false;
                setTimeout(function () { fakeMouse("mouseup", event, 0); }, 0);
            }, true);
        });
        ["mousedown", "mousemove", "mouseup", "contextmenu"].forEach(function (type) {
            window.addEventListener(type, function (event) {
                if (isTyrano()) return;
                var caps = event.sourceCapabilities;
                if (!event.isTrusted || !caps || !caps.firesTouchEvents) return;
                event.stopImmediatePropagation();
                if (type === "contextmenu") event.preventDefault();
            }, true);
        });
        var noCallout = document.createElement("style");
        // a held finger must not start selecting text: that cancels the touch
        noCallout.textContent = "html { -webkit-touch-callout: none; -webkit-user-select: none; user-select: none; }" +
                                " input, textarea, [contenteditable] { -webkit-user-select: text; user-select: text; }";
        (document.head || document.documentElement).appendChild(noCallout);
    }

    // Construct 2's Touch plugin calls preventDefault() on touch pointerdown,
    // which cancels Chromium's compatibility mouse events so the Mouse plugin
    // never receives clicks or cursor coordinates on touchscreens. Convert
    // touch pointers into mousemove/mousedown/mouseup (matching desktop NW.js),
    // which drives both the Mouse plugin and Touch (useMouseInput) cleanly.
    function isConstruct2() {
        return typeof window.cr_createRuntime === "function";
    }

    var c2TouchDown = false;
    window.addEventListener("pointerdown", function (event) {
        if (!isConstruct2() || event.pointerType === "mouse" || !event.isPrimary) return;
        event.stopImmediatePropagation();
        c2TouchDown = true;
        fakeMouse("mousemove", event, 0);
        fakeMouse("mousedown", event, 1);
    }, true);
    window.addEventListener("pointermove", function (event) {
        if (!isConstruct2() || event.pointerType === "mouse" || !event.isPrimary || !c2TouchDown) return;
        event.stopImmediatePropagation();
        fakeMouse("mousemove", event, 1);
    }, true);
    ["pointerup", "pointercancel"].forEach(function (type) {
        window.addEventListener(type, function (event) {
            if (!isConstruct2() || event.pointerType === "mouse" || !event.isPrimary || !c2TouchDown) return;
            event.stopImmediatePropagation();
            c2TouchDown = false;
            fakeMouse("mouseup", event, 0);
        }, true);
    });
    ["touchstart", "touchmove", "touchend", "touchcancel"].forEach(function (type) {
        window.addEventListener(type, function (event) {
            if (isConstruct2()) event.stopImmediatePropagation();
        }, {capture: true, passive: true});
    });
    ["mousedown", "mousemove", "mouseup", "contextmenu"].forEach(function (type) {
        window.addEventListener(type, function (event) {
            if (!isConstruct2()) return;
            var caps = event.sourceCapabilities;
            if (!event.isTrusted || !caps || !caps.firesTouchEvents) return;
            event.stopImmediatePropagation();
            if (type === "contextmenu") event.preventDefault();
        }, true);
    });

    /* ---------- Cocos Creator desktop builds on a touch screen ---------- */

    // On a desktop, Cocos Creator 2.x turns each click into a touch and a
    // mouse event; on a phone it makes only the touch, so the parts of a
    // desktop game that listen for mouse events (MOUSE_DOWN, MOUSE_ENTER)
    // never see a tap. Make the mouse events too, the way the desktop does.
    function cocosInput() {
        var cc = window.cc;
        if (!cc || !cc.sys || !cc.sys.isMobile || !cc.game || !cc.internal || !cc.Event || !cc.Event.EventMouse) return null;
        var input = cc.internal.inputManager;
        if (!input || !input._isRegisterEvent || !cc.internal.eventManager || typeof input.getMouseEvent !== "function") return null;
        return input;
    }

    var cocosTouchId = null;
    function cocosMouse(input, touch, type, pressed) {
        var rect = input._canvasBoundingRect;
        var event = input.getMouseEvent(input.getPointByEvent(touch, rect), rect, type);
        event.setButton(pressed ? 0 : null);
        window.cc.internal.eventManager.dispatchEvent(event);
    }

    ["touchstart", "touchmove", "touchend", "touchcancel"].forEach(function (type) {
        window.addEventListener(type, function (event) {
            var input = cocosInput();
            if (!input || event.target !== window.cc.game.canvas) return;
            var touch = null;
            for (var i = 0; i < event.changedTouches.length; i++) {
                var t = event.changedTouches[i];
                if (type === "touchstart" ? cocosTouchId === null : t.identifier === cocosTouchId) { touch = t; break; }
            }
            if (!touch) return;
            var copy = {pageX: touch.pageX, pageY: touch.pageY, clientX: touch.clientX, clientY: touch.clientY};
            var Mouse = window.cc.Event.EventMouse;
            if (type === "touchstart") cocosTouchId = touch.identifier;
            else if (type !== "touchmove") cocosTouchId = null;
            // after the engine has handled the touch itself, as on a desktop
            setTimeout(function () {
                if (type === "touchstart") {
                    cocosMouse(input, copy, Mouse.MOVE, false);
                    cocosMouse(input, copy, Mouse.DOWN, true);
                }
                else if (type === "touchmove") cocosMouse(input, copy, Mouse.MOVE, true);
                else cocosMouse(input, copy, Mouse.UP, true);
            }, 0);
        }, {capture: true, passive: true});
    });

    /* ---------- right click (two-finger tap) ---------- */

    // x and y are fractions of the view; the click goes to the element
    // there, inside frames too
    function rightClickAt(win, x, y) {
        var element = win.document.elementFromPoint(x, y);
        if (element && element.tagName === "IFRAME") {
            try {
                var rect = element.getBoundingClientRect();
                if (element.contentWindow && element.contentWindow.document) {
                    return rightClickAt(element.contentWindow, x - rect.left - element.clientLeft, y - rect.top - element.clientTop);
                }
            }
            catch (e) {}
        }
        if (!element) element = win.document.body || win.document.documentElement;
        var options = {bubbles: true, cancelable: true, view: win, clientX: x, clientY: y, screenX: x, screenY: y, button: 2, buttons: 2};
        element.dispatchEvent(new win.MouseEvent("mousedown", options));
        options.buttons = 0;
        element.dispatchEvent(new win.MouseEvent("mouseup", options));
        element.dispatchEvent(new win.MouseEvent("contextmenu", options));
    }

    window.__winlatorRightClick = function (x, y) {
        rightClickAt(window, x * window.innerWidth, y * window.innerHeight);
    };

    /* ---------- left button for taps sent as mouse input ---------- */

    // Taps reach mouse-driven games (TyranoScript) as mouse input, but the
    // WebView makes no mouse press from it, only moves. The app tells us
    // when the finger goes down and up; press the button here.
    var pressed = null;

    function leftButtonAt(win, x, y, down, click) {
        var element = win.document.elementFromPoint(x, y);
        if (element && element.tagName === "IFRAME") {
            try {
                var rect = element.getBoundingClientRect();
                if (element.contentWindow && element.contentWindow.document) {
                    return leftButtonAt(element.contentWindow, x - rect.left - element.clientLeft, y - rect.top - element.clientTop, down, click);
                }
            }
            catch (e) {}
        }
        if (!element) element = win.document.body || win.document.documentElement;
        var options = {bubbles: true, cancelable: true, composed: true, view: win, clientX: x, clientY: y, screenX: x, screenY: y,
                       button: 0, buttons: down ? 1 : 0, detail: 1};
        var pointer = {pointerId: 1, pointerType: "mouse", isPrimary: true, width: 1, height: 1, pressure: down ? 0.5 : 0};
        for (var key in options) pointer[key] = options[key];
        var PointerCtor = win.PointerEvent || win.MouseEvent;
        var prevented = !element.dispatchEvent(new PointerCtor(down ? "pointerdown" : "pointerup", pointer));
        if (!prevented) element.dispatchEvent(new win.MouseEvent(down ? "mousedown" : "mouseup", options));
        if (down) {
            pressed = {win: win, element: element};
            return;
        }
        // a click goes to the element both the press and the release were on
        var target = element;
        if (pressed && pressed.win === win) {
            while (target && !target.contains(pressed.element)) target = target.parentElement;
        }
        pressed = null;
        if (target && click) target.dispatchEvent(new win.MouseEvent("click", options));
    }

    // state 1 presses, 0 releases and clicks, -1 (touch cancelled) releases only
    window.__winlatorMouseButton = function (x, y, state) {
        leftButtonAt(window, x * window.innerWidth, y * window.innerHeight, state === 1, state === 0);
    };

    /* ---------- virtual mouse: moves and wheel ---------- */

    // The app's virtual mouse (a touchpad on the screen) moves a pointer;
    // the page sees mouse moves there, with the button held while dragging.
    function mouseTargetAt(win, x, y) {
        var element = win.document.elementFromPoint(x, y);
        if (element && element.tagName === "IFRAME") {
            try {
                var rect = element.getBoundingClientRect();
                if (element.contentWindow && element.contentWindow.document) {
                    return mouseTargetAt(element.contentWindow, x - rect.left - element.clientLeft, y - rect.top - element.clientTop);
                }
            }
            catch (e) {}
        }
        return {win: win, element: element || win.document.body || win.document.documentElement, x: x, y: y};
    }

    var lastMouse = null;

    window.__winlatorMouseMove = function (x, y) {
        var t = mouseTargetAt(window, x * window.innerWidth, y * window.innerHeight);
        var options = {bubbles: true, cancelable: true, composed: true, view: t.win, clientX: t.x, clientY: t.y, screenX: t.x, screenY: t.y,
                       movementX: lastMouse ? t.x - lastMouse.x : 0, movementY: lastMouse ? t.y - lastMouse.y : 0,
                       button: 0, buttons: pressed ? 1 : 0};
        lastMouse = t;
        var pointer = {pointerId: 1, pointerType: "mouse", isPrimary: true, width: 1, height: 1, pressure: pressed ? 0.5 : 0};
        for (var key in options) pointer[key] = options[key];
        var PointerCtor = t.win.PointerEvent || t.win.MouseEvent;
        var prevented = !t.element.dispatchEvent(new PointerCtor("pointermove", pointer));
        if (!prevented) t.element.dispatchEvent(new t.win.MouseEvent("mousemove", options));
    };

    // dy in pixels, positive scrolls down like a wheel turned towards you
    window.__winlatorWheel = function (x, y, dy) {
        var t = mouseTargetAt(window, x * window.innerWidth, y * window.innerHeight);
        var WheelCtor = t.win.WheelEvent || WheelEvent;
        t.element.dispatchEvent(new WheelCtor("wheel", {bubbles: true, cancelable: true, composed: true, view: t.win,
            clientX: t.x, clientY: t.y, screenX: t.x, screenY: t.y, deltaX: 0, deltaY: dy, deltaMode: 0}));
    };

    /* ---------- media errors ---------- */

    // audio and video fail without a word in the console; say why
    var mediaProto = window.HTMLMediaElement && HTMLMediaElement.prototype;
    if (mediaProto && mediaProto.play) {
        var realPlay = mediaProto.play;
        var reportError = function () {
            // a game stops a sound by clearing its src; not a failure
            if (!this.getAttribute("src") && !this.querySelector("source")) return;
            var error = this.error;
            console.error("media error " + (error ? error.code + " " + (error.message || "") : "?") + ": " + this.currentSrc);
        };
        mediaProto.play = function () {
            if (!this.__winlatorWatched) {
                this.__winlatorWatched = true;
                this.addEventListener("error", reportError);
            }
            var media = this;
            var result = realPlay.apply(this, arguments);
            if (result && result.catch) {
                result.catch(function (e) {
                    console.error("media play failed: " + (e && e.name) + " " + (e && e.message) + ": " + (media.currentSrc || media.src));
                });
            }
            return result;
        };
    }

    /* ---------- the game's own URL schemes ---------- */

    // An Electron game may register a scheme (protocol.handle("game-media", ...))
    // and use absolute game-media://... URLs in its page. The WebView doesn't
    // know the scheme: requests go to the game's handler, which may decrypt,
    // and fall back to our server.
    var schemeRouting = {known: {}, handlers: {}, page: {}};
    var realFetch = window.fetch ? window.fetch.bind(window) : null;

    function schemeOf(url) {
        var m = /^([a-z][a-z0-9+.\-]*):\/\//i.exec(String(url));
        return m ? m[1].toLowerCase() : null;
    }

    function isSchemeUrl(url) {
        var scheme = typeof url === "string" || url instanceof URL ? schemeOf(url) : null;
        return !!(scheme && schemeRouting.known[scheme]);
    }

    function schemeServerUrl(url) {
        var u = new URL(String(url));
        return location.origin + (u.pathname.charAt(0) === "/" ? "" : "/") + u.pathname + u.search + u.hash;
    }

    var schemeErrors = 0;
    function schemeFetch(url, init) {
        url = String(url);
        var scheme = schemeOf(url), handler = schemeRouting.handlers[scheme];
        if (!handler || schemeRouting.page[scheme]) return realFetch(schemeServerUrl(url), init);
        var request;
        try { request = new Request(url, init); }
        catch (e) { request = {url: url, method: (init && init.method) || "GET", headers: new Headers(init && init.headers)}; }
        return Promise.resolve().then(function () { return handler(request); }).then(function (response) {
            if (response && response.status !== 404) return response;
            return realFetch(schemeServerUrl(url), init);
        }, function (e) {
            if (schemeErrors++ < 5) console.error(scheme + ":// handler: " + (e && e.stack || e));
            return realFetch(schemeServerUrl(url), init);
        });
    }

    if (realFetch) {
        window.fetch = function (input, init) {
            var url = input instanceof Request ? input.url : input;
            if (!isSchemeUrl(url)) return realFetch(input, init);
            if (input instanceof Request && !init) init = {method: input.method, headers: input.headers};
            return schemeFetch(url, init);
        };
    }

    // XHR: fetch through the handler, then let the XHR read a blob: URL of the result
    (function () {
        var proto = window.XMLHttpRequest && XMLHttpRequest.prototype;
        if (!proto) return;
        var realOpen = proto.open, realSend = proto.send, realHeader = proto.setRequestHeader;
        proto.open = function (method, url, async) {
            this.__winlatorScheme = null;
            if (!isSchemeUrl(url)) {
                noteGameLoad(url);
                return realOpen.apply(this, arguments);
            }
            var args = Array.prototype.slice.call(arguments);
            var scheme = schemeOf(url);
            if (async === false || !schemeRouting.handlers[scheme] || schemeRouting.page[scheme]) {
                args[1] = schemeServerUrl(url);
                return realOpen.apply(this, args);
            }
            this.__winlatorScheme = {args: args, url: String(url), headers: []};
            args = args.slice();
            args[1] = location.origin + "/__winlator/pending";
            return realOpen.apply(this, args);
        };
        proto.setRequestHeader = function (name, value) {
            if (this.__winlatorScheme) this.__winlatorScheme.headers.push([name, value]);
            return realHeader.apply(this, arguments);
        };
        proto.send = function (body) {
            var pending = this.__winlatorScheme;
            if (!pending) return realSend.apply(this, arguments);
            this.__winlatorScheme = null;
            var xhr = this, init = {method: pending.args[0], headers: pending.headers};
            schemeFetch(pending.url, init).then(function (response) { return response.blob(); }).then(function (blob) {
                var blobUrl = URL.createObjectURL(blob);
                var args = pending.args.slice();
                args[0] = "GET";
                args[1] = blobUrl;
                realOpen.apply(xhr, args);
                xhr.addEventListener("loadend", function () { URL.revokeObjectURL(blobUrl); });
                realSend.call(xhr);
            }, function () {
                var args = pending.args.slice();
                args[1] = schemeServerUrl(pending.url);
                realOpen.apply(xhr, args);
                pending.headers.forEach(function (h) { realHeader.apply(xhr, h); });
                realSend.call(xhr, body);
            });
        };
    })();

    // workers (an image loader that fetches in a worker) can't reach the
    // handler: URLs in messages to them become blob: URLs of its answer
    (function () {
        var proto = window.Worker && Worker.prototype;
        if (!proto || !proto.postMessage) return;
        var realPost = proto.postMessage;
        function collect(value, depth, found) {
            if (typeof value === "string") { if (isSchemeUrl(value)) found.push(value); }
            else if (value && typeof value === "object" && depth < 4 && !ArrayBuffer.isView(value) && !(value instanceof ArrayBuffer)) {
                Object.keys(value).forEach(function (key) { collect(value[key], depth + 1, found); });
            }
            return found;
        }
        function replace(value, depth, map) {
            if (typeof value === "string") return map[value] || value;
            if (Array.isArray(value) && depth < 4) return value.map(function (item) { return replace(item, depth + 1, map); });
            if (value && typeof value === "object" && depth < 4 && Object.getPrototypeOf(value) === Object.prototype) {
                var copy = {};
                Object.keys(value).forEach(function (key) { copy[key] = replace(value[key], depth + 1, map); });
                return copy;
            }
            return value;
        }
        proto.postMessage = function (message) {
            var urls = collect(message, 0, []);
            if (!urls.length) return realPost.apply(this, arguments);
            var worker = this, rest = Array.prototype.slice.call(arguments, 1), map = {};
            Promise.all(urls.map(function (url) {
                var scheme = schemeOf(url);
                if (!schemeRouting.handlers[scheme] || schemeRouting.page[scheme]) { map[url] = schemeServerUrl(url); return null; }
                return schemeFetch(url).then(function (response) {
                    if (!response.ok) throw new Error("HTTP " + response.status);
                    return response.blob();
                }).then(function (blob) {
                    var blobUrl = map[url] = URL.createObjectURL(blob);
                    setTimeout(function () { URL.revokeObjectURL(blobUrl); }, 60000);
                }, function () { map[url] = schemeServerUrl(url); });
            })).then(function () {
                realPost.apply(worker, [replace(message, 0, map)].concat(rest));
            });
        };
    })();

    // <img>, <audio>, <video> and <source> src: a blob: URL of the handler's answer
    function routeElementSrc(element, url, realSet) {
        var token = element.__winlatorSrcToken = (element.__winlatorSrcToken || 0) + 1;
        var scheme = schemeOf(url);
        if (!schemeRouting.handlers[scheme] || schemeRouting.page[scheme]) { realSet.call(element, schemeServerUrl(url)); return; }
        schemeFetch(url).then(function (response) {
            if (!response.ok) throw new Error("HTTP " + response.status);
            return response.blob();
        }).then(function (blob) {
            if (element.__winlatorSrcToken !== token) return;
            if (element.__winlatorBlob) URL.revokeObjectURL(element.__winlatorBlob);
            var blobUrl = element.__winlatorBlob = URL.createObjectURL(blob);
            if (element instanceof HTMLImageElement) {
                element.addEventListener("load", function () {
                    if (element.__winlatorBlob === blobUrl) { URL.revokeObjectURL(blobUrl); element.__winlatorBlob = null; }
                }, {once: true});
            }
            realSet.call(element, blobUrl);
        }).catch(function () {
            if (element.__winlatorSrcToken === token) realSet.call(element, schemeServerUrl(url));
        });
    }

    [window.HTMLImageElement, window.HTMLMediaElement, window.HTMLSourceElement].forEach(function (type) {
        var desc = type && Object.getOwnPropertyDescriptor(type.prototype, "src");
        if (!desc || !desc.set) return;
        Object.defineProperty(type.prototype, "src", {
            configurable: true, enumerable: desc.enumerable, get: desc.get,
            set: function (value) {
                if (isSchemeUrl(value)) routeElementSrc(this, String(value), desc.set);
                else {
                    this.__winlatorSrcToken = (this.__winlatorSrcToken || 0) + 1;
                    noteGameLoad(value);
                    desc.set.call(this, value);
                }
            }
        });
    });
    (function () {
        var realSetAttribute = Element.prototype.setAttribute;
        Element.prototype.setAttribute = function (name, value) {
            if (String(name).toLowerCase() === "src" && isSchemeUrl(value) &&
                (this instanceof HTMLImageElement || this instanceof HTMLMediaElement || this instanceof HTMLSourceElement)) {
                this.src = value;
                return;
            }
            return realSetAttribute.apply(this, arguments);
        };
    })();

    /* ---------- Electron ---------- */

    // An Electron game is a page plus a main script that opens it in a
    // window and a preload script that gives the page a few functions. Run
    // the main script here with a stand-in "electron" module: its window is
    // this page, its preload runs before the page's scripts and its IPC
    // stays inside the page.
    function looseObject(base) {
        return new Proxy(base, {
            get: function (target, name) {
                if (name in target) return target[name];
                if (typeof name === "symbol" || name === "then" || name === "toJSON") return undefined;
                return function () {};
            }
        });
    }

    var pageModules = {};

    function isPath(name, dir) {
        var info = bridge.stat(name);
        if (info == null) return false;
        return dir === undefined || !!JSON.parse(info).dir === dir;
    }

    // node_modules/<package>[/sub/path] in dir or a folder above it
    function findPackageDir(dir, request) {
        if (/^(\.{0,2}\/|[a-z]+:)/i.test(request) || request.indexOf("\\") >= 0) return null;
        var parts = request.split("/");
        var pkg = request.charAt(0) === "@" ? parts.slice(0, 2).join("/") : parts[0];
        if (!pkg || pkg === "@") return null;
        for (dir = path.resolve(dir); ; dir = path.dirname(dir)) {
            if (path.basename(dir) !== "node_modules") {
                var base = path.join(dir, "node_modules", pkg);
                if (isPath(base, true)) return path.join(dir, "node_modules", request);
            }
            if (dir === "/" || dir === path.dirname(dir)) return null;
        }
    }

    // "exports" of a package.json: the file for "." or "./sub", preferring ESM
    function pickExport(value) {
        if (typeof value === "string") return value;
        if (Array.isArray(value)) { for (var i = 0; i < value.length; i++) { var v = pickExport(value[i]); if (v) return v; } return null; }
        if (value && typeof value === "object") {
            var keys = ["browser", "import", "default", "require", "node"];
            for (var k = 0; k < keys.length; k++) if (keys[k] in value) { var r = pickExport(value[keys[k]]); if (r) return r; }
        }
        return null;
    }

    function resolvePackageFile(dir, request) {
        var parts = request.split("/");
        var count = request.charAt(0) === "@" ? 2 : 1;
        var pkg = parts.slice(0, count).join("/"), sub = parts.slice(count).join("/");
        var base = findPackageDir(dir, pkg);
        if (!base) return null;
        var json = {};
        try { json = JSON.parse(bridge.readText(base + "/package.json") || "{}"); } catch (e) {}
        var target = null;
        if (json.exports !== undefined) {
            var exp = json.exports;
            if (typeof exp === "string" || Array.isArray(exp) || (exp && !Object.keys(exp).some(function (k) { return k.charAt(0) === "."; }))) {
                if (!sub) target = pickExport(exp);
            }
            else if (exp) target = pickExport(exp[sub ? "./" + sub : "."]);
        }
        if (!target) target = sub || json.module || json.main || "index.js";
        var file = path.resolve(base, target);
        var tries = [file, file + ".js", file + ".mjs", file + ".cjs", file + "/index.js"];
        for (var i = 0; i < tries.length; i++) if (isPath(tries[i], false)) return tries[i];
        return null;
    }

    function isEsmFile(file) {
        if (/\.mjs$/i.test(file)) return true;
        if (/\.cjs$/i.test(file)) return false;
        for (var dir = path.dirname(file); ; dir = path.dirname(dir)) {
            var text = isPath(dir + "/package.json", false) ? bridge.readText(dir + "/package.json") : null;
            if (text) { try { return JSON.parse(text).type === "module"; } catch (e) { return false; } }
            if (dir === "/" || dir === path.dirname(dir)) return false;
        }
    }

    function asNamespace(exports) {
        if (exports && exports.__esModule) return exports;
        var ns = {default: exports};
        if (exports && (typeof exports === "object" || typeof exports === "function")) {
            Object.keys(exports).forEach(function (key) { if (key !== "default") ns[key] = exports[key]; });
        }
        return ns;
    }

    // import() inside a main-process script: the page's own import() would
    // resolve bare names against the page; find the file like Node does
    function moduleImporter(dirname, cache, builtin) {
        return function (request) {
            request = String(request);
            return new Promise(function (resolve, reject) {
                try {
                    if (/^(https?|blob|data):/i.test(request)) { resolve(import(request)); return; }
                    var file = null;
                    if (/^\.{0,2}\//.test(request)) file = path.resolve(dirname, request);
                    else if (/^file:/i.test(request)) file = path.resolve(request.replace(/^file:\/+([A-Za-z]:)?/i, "/"));
                    else {
                        var bare = request.replace(/^node:/, "");
                        if (bare === "electron" || bare.indexOf("electron/") === 0 || Object.prototype.hasOwnProperty.call(modules, bare)) {
                            resolve(asNamespace(builtin(request)));
                            return;
                        }
                        file = resolvePackageFile(dirname, request);
                        if (!file) { resolve(asNamespace(builtin(request))); return; }
                    }
                    if (isEsmFile(file)) resolve(import(location.origin + encodeURI(file)));
                    else resolve(asNamespace(loadModule(file, cache, builtin)));
                }
                catch (e) { reject(e); }
            });
        };
    }

    function loadModule(file, cache, builtin) {
        file = path.resolve(file);
        var candidates = [file, file + ".js", file + ".cjs", file + ".json"];
        if (isPath(file, true)) {
            try {
                var main = JSON.parse(bridge.readText(file + "/package.json") || "{}").main;
                if (typeof main === "string" && main && main !== "." && main !== "./") {
                    var mainFile = path.resolve(file, main);
                    candidates.push(mainFile, mainFile + ".js", mainFile + ".cjs", mainFile + ".json", mainFile + "/index.js");
                }
            } catch (e) {}
        }
        candidates.push(file + "/index.js", file + "/index.cjs", file + "/index.json");
        for (var i = 0; i < candidates.length; i++) {
            var name = candidates[i];
            if (cache[name]) return cache[name].exports;
            var info = bridge.stat(name);
            if (info == null || JSON.parse(info).dir) continue;
            if (/\.node$/i.test(name)) {
                // native addons are Windows DLLs; the WebView can't load them
                var nativeError = new Error("Cannot load native module '" + name + "' (Windows .node addon)");
                nativeError.code = "ERR_DLOPEN_FAILED";
                throw nativeError;
            }
            var text = bridge.readText(name);
            if (text == null) continue;
            if (text.charCodeAt(0) === 0xfeff) text = text.slice(1);
            var module = {exports: {}, id: name, filename: name, loaded: false};
            cache[name] = module;
            if (/\.json$/i.test(name)) {
                module.exports = JSON.parse(text);
                return module.exports;
            }
            var dirname = path.dirname(name);
            var localRequire = function (request) {
                request = String(request);
                if (/^\.{0,2}\//.test(request) || request === "." || request === "..") {
                    return loadModule(path.resolve(dirname, request), cache, builtin);
                }
                var bare = request.replace(/^node:/, "");
                if (!Object.prototype.hasOwnProperty.call(modules, bare)) {
                    var packageDir = findPackageDir(dirname, request);
                    if (packageDir) return loadModule(packageDir, cache, builtin);
                }
                return builtin(request);
            };
            localRequire.resolve = function (request) { return path.resolve(dirname, request); };
            localRequire.main = process.mainModule;
            var source = text.replace(/^#!.*/, "").replace(/(^|[^.\w$])import\s*\(/g, "$1__winlatorImport(");
            var run = new Function("exports", "require", "module", "__filename", "__dirname", "process", "Buffer", "global", "__winlatorImport",
                                   source + "\n//# sourceURL=" + location.origin + name);
            try {
                run.call(module.exports, module.exports, localRequire, module, name, dirname, process, Buffer, window, moduleImporter(dirname, cache, builtin));
            }
            catch (e) {
                delete cache[name];
                throw e;
            }
            module.loaded = true;
            return module.exports;
        }
        var error = new Error("Cannot find module '" + file + "'");
        error.code = "MODULE_NOT_FOUND";
        throw error;
    }

    function startElectron(mainScript) {
        var ipcMain = new EventEmitter();
        var invokeHandlers = {};
        var ipcRenderer = new EventEmitter();
        var zoomFactor = 1;
        var cssKeys = 0;
        var packageJson = {};
        try { packageJson = JSON.parse(bridge.readText("/package.json") || "{}"); } catch (e) {}

        // Electron's zoom makes the page's viewport smaller; CSS zoom only
        // scales, so the root also gets the size of the zoomed viewport
        function setZoom(factor) {
            zoomFactor = factor > 0 ? factor : 1;
            var style = document.documentElement.style;
            style.zoom = zoomFactor === 1 ? "" : String(zoomFactor);
            style.width = zoomFactor === 1 ? "" : (100 / zoomFactor) + "vw";
            style.height = zoomFactor === 1 ? "" : (100 / zoomFactor) + "vh";
        }

        function insertCss(css) {
            var key = "winlator-css-" + (++cssKeys);
            var style = document.createElement("style");
            style.id = key;
            style.textContent = css;
            (document.head || document.documentElement).appendChild(style);
            return key;
        }

        function display() {
            var size = {width: window.innerWidth, height: window.innerHeight};
            var bounds = {x: 0, y: 0, width: size.width, height: size.height};
            return {id: 1, size: size, workAreaSize: size, bounds: bounds, workArea: bounds, scaleFactor: window.devicePixelRatio || 1, rotation: 0};
        }

        var webContents = new EventEmitter();
        var customUserAgent = navigator.userAgent;
        webContents.id = 1;
        // schemes the game serves itself (protocol.handle, registerFileProtocol...):
        // their pages and files come from our server, like the rest of the game
        var customSchemes = schemeRouting.known;
        // privileged schemes are only declared; handled ones have a handler
        var handledSchemes = {};
        var declareScheme = function (scheme) { if (scheme) customSchemes[String(scheme).toLowerCase()] = true; };
        var addScheme = function (scheme) {
            if (scheme) customSchemes[String(scheme).toLowerCase()] = handledSchemes[String(scheme).toLowerCase()] = true;
            return true;
        };
        // the game's handler answers requests for its scheme (it may decrypt);
        // the page's own requests to such a scheme go through it (see schemeFetch)
        var addHandler = function (scheme, handler) {
            addScheme(scheme);
            if (scheme && typeof handler === "function") schemeRouting.handlers[String(scheme).toLowerCase()] = handler;
            return true;
        };
        // older callback API: callback(Buffer | {data, mimeType, statusCode, headers})
        var addCallbackHandler = function (scheme, handler) {
            if (typeof handler !== "function") return addScheme(scheme);
            return addHandler(scheme, function (request) {
                return new Promise(function (resolve) {
                    var headers = {};
                    request.headers.forEach(function (value, key) { headers[key] = value; });
                    handler({url: request.url, method: request.method, headers: headers, referrer: ""}, function (result) {
                        if (result && typeof result === "object" && !ArrayBuffer.isView(result)) {
                            var init = {status: result.statusCode || 200, headers: result.headers || {}};
                            if (result.mimeType) init.headers["Content-Type"] = result.mimeType;
                            resolve(new Response(result.data === undefined ? null : result.data, init));
                        }
                        else if (result === undefined || result === null || typeof result === "number") resolve(new Response(null, {status: 404}));
                        else resolve(new Response(result));
                    });
                });
            });
        };
        var protocol = looseObject({
            registerSchemesAsPrivileged: function (list) { (list || []).forEach(function (item) { declareScheme(item && item.scheme); }); },
            handle: addHandler, registerFileProtocol: addScheme, registerBufferProtocol: addCallbackHandler,
            registerStringProtocol: addCallbackHandler, registerHttpProtocol: addScheme, registerStreamProtocol: addScheme,
            interceptFileProtocol: addScheme, interceptBufferProtocol: addCallbackHandler, interceptStringProtocol: addCallbackHandler,
            interceptHttpProtocol: addScheme, interceptStreamProtocol: addScheme,
            isProtocolHandled: function (scheme) { return !!handledSchemes[String(scheme).toLowerCase()]; },
            isProtocolRegistered: function (scheme) { return !!handledSchemes[String(scheme).toLowerCase()]; },
            unhandle: function (scheme) {
                scheme = String(scheme).toLowerCase();
                delete handledSchemes[scheme];
                delete schemeRouting.handlers[scheme];
            },
            unregisterProtocol: function (scheme) { protocol.unhandle(scheme); return true; }
        });
        var defaultSession = looseObject({
            protocol: protocol,
            webRequest: looseObject({}),
            clearCache: function () { return Promise.resolve(); },
            clearStorageData: function () { return Promise.resolve(); },
            setPermissionRequestHandler: function () {}, setPermissionCheckHandler: function () {},
            getUserAgent: function () { return navigator.userAgent; }, setUserAgent: function () {}
        });
        webContents.session = defaultSession;
        webContents.getUserAgent = function () { return customUserAgent; };
        webContents.setUserAgent = function (ua) { customUserAgent = String(ua || navigator.userAgent); };
        webContents.executeJavaScript = function (code) {
            return new Promise(function (resolve) { resolve((0, eval)(code)); });
        };
        webContents.insertCSS = function (css) { return Promise.resolve(insertCss(css)); };
        webContents.removeInsertedCSS = function (key) { var style = document.getElementById(key); if (style) style.remove(); return Promise.resolve(); };
        webContents.setZoomFactor = setZoom;
        webContents.getZoomFactor = function () { return zoomFactor; };
        webContents.setZoomLevel = function (level) { setZoom(Math.pow(1.2, level)); };
        webContents.getZoomLevel = function () { return Math.log(zoomFactor) / Math.log(1.2); };
        webContents.getURL = function () { return location.href; };
        webContents.getTitle = function () { return document.title; };
        webContents.isLoading = function () { return document.readyState !== "complete"; };
        webContents.isDestroyed = function () { return false; };
        webContents.reload = function () { location.reload(); };
        webContents.send = function (channel) {
            var args = Array.prototype.slice.call(arguments, 1);
            ipcRenderer.emit.apply(ipcRenderer, [channel, {sender: ipcRenderer}].concat(args));
        };
        webContents = looseObject(webContents);

        var mainWindow = null;

        function loadPage(file) {
            var target = new URL(String(file).replace(/\\/g, "/").replace(/^file:\/\/\/?[A-Za-z]:/i, "").replace(/^file:\/+/i, "/"), location.origin + "/");
            // the game's own scheme (electron-serve's app://-/...) is served by our server
            if (customSchemes[target.protocol.replace(/:$/, "").toLowerCase()]) {
                // the page itself comes from our server, not from the game's handler
                schemeRouting.page[target.protocol.replace(/:$/, "").toLowerCase()] = true;
                target = new URL((target.pathname || "/") + target.search + target.hash, location.origin + "/");
            }
            if (target.origin === location.origin && target.pathname !== location.pathname) location.replace(target.href);
            else if (target.origin !== location.origin) location.href = target.href;
            return Promise.resolve();
        }

        function BrowserWindow(options) {
            options = options || {};
            var win = new EventEmitter();
            win.id = 1;
            win.webContents = webContents;
            win.loadFile = function (file) { return loadPage("/" + path.resolve(String(file)).replace(/^\/+/, "")); };
            win.loadURL = function (url) { return loadPage(url); };
            win.setTitle = function (title) { document.title = title; };
            win.getTitle = function () { return document.title; };
            win.isDestroyed = function () { return false; };
            win.isVisible = function () { return true; };
            win.isFullScreen = win.isMaximized = function () { return true; };
            win.isMinimized = function () { return false; };
            win.getContentSize = win.getSize = function () { return [window.innerWidth, window.innerHeight]; };
            win.getBounds = win.getContentBounds = function () { return {x: 0, y: 0, width: window.innerWidth, height: window.innerHeight}; };
            win.close = win.destroy = function () { bridge.exit(); };
            mainWindow = looseObject(win);

            if (options.webPreferences && options.webPreferences.nodeIntegration) {
                window.global = window;
                window.require = rendererRequire;
                window.process = process;
                window.Buffer = Buffer;
                window.__dirname = "/";
            }
            // the window's extra arguments are in its renderer's process.argv
            var extraArgs = options.webPreferences && options.webPreferences.additionalArguments;
            if (Array.isArray(extraArgs)) process.argv = process.argv.concat(extraArgs.map(String));
            var preload = options.webPreferences && options.webPreferences.preload;
            if (preload) {
                try { loadModule(preload, {}, rendererRequire); }
                catch (e) { console.error("Electron preload: " + (e && e.stack || e)); }
                // Electron tells the preload that it has run (process.once("loaded", ...))
                try { process.emit("loaded"); }
                catch (e) { console.error("Electron preload loaded: " + (e && e.stack || e)); }
            }
            if (options.title) document.title = options.title;
            if (options.webPreferences && options.webPreferences.zoomFactor) setZoom(options.webPreferences.zoomFactor);
            return mainWindow;
        }
        BrowserWindow.getAllWindows = function () { return mainWindow ? [mainWindow] : []; };
        BrowserWindow.getFocusedWindow = function () { return mainWindow; };
        BrowserWindow.fromWebContents = BrowserWindow.fromId = function () { return mainWindow; };

        window.addEventListener("DOMContentLoaded", function () { webContents.emit("dom-ready", {}); });
        window.addEventListener("load", function () {
            webContents.emit("did-finish-load", {});
            webContents.emit("did-stop-loading", {});
            if (mainWindow) {
                mainWindow.emit("ready-to-show", {});
                mainWindow.emit("show", {});
            }
        });
        window.addEventListener("resize", function () {
            if (!mainWindow) return;
            mainWindow.emit("resize", {});
            mainWindow.emit("resized", {});
        });

        var ready = false, readyCallbacks = [];
        var app = new EventEmitter();
        app.isPackaged = true;
        app.commandLine = looseObject({hasSwitch: function () { return false; }, getSwitchValue: function () { return ""; }});
        app.whenReady = function () {
            if (ready) return Promise.resolve();
            return new Promise(function (resolve) { readyCallbacks.push(resolve); });
        };
        app.isReady = function () { return ready; };
        app.getName = function () { return packageJson.productName || packageJson.name || document.title; };
        app.getVersion = function () { return packageJson.version || "1.0.0"; };
        app.getAppPath = function () { return "/"; };
        app.getPath = function (name) { return name === "exe" ? "/game.exe" : "/"; };
        app.getLocale = app.getSystemLocale = function () { return navigator.language || "en-US"; };
        app.requestSingleInstanceLock = function () { return true; };
        app.quit = app.exit = function () { bridge.exit(); };
        app = looseObject(app);

        var mainElectron = {
            app: app, BrowserWindow: BrowserWindow, ipcMain: ipcMain,
            screen: looseObject({
                getPrimaryDisplay: display, getDisplayNearestPoint: display, getDisplayMatching: display,
                getAllDisplays: function () { return [display()]; },
                getCursorScreenPoint: function () { return {x: 0, y: 0}; },
                on: noop
            }),
            shell: looseObject({openExternal: function (url) { window.open(url, "_blank"); return Promise.resolve(); }}),
            dialog: looseObject({
                showMessageBox: function () { return Promise.resolve({response: 0, checkboxChecked: false}); },
                showMessageBoxSync: function () { return 0; },
                showErrorBox: function (title, content) { console.error(title + ": " + content); }
            }),
            Menu: looseObject({buildFromTemplate: function () { return looseObject({}); }}),
            globalShortcut: looseObject({}), protocol: protocol, nativeTheme: looseObject({}),
            session: {defaultSession: defaultSession, fromPartition: function () { return defaultSession; }}, powerSaveBlocker: looseObject({}),
            nativeImage: looseObject({createFromPath: function () { return looseObject({}); }}),
            crashReporter: looseObject({getLastCrashReport: function () { return null; }, getUploadedReports: function () { return []; }})
        };
        // other modules (autoUpdater, powerMonitor...): objects whose methods do nothing
        mainElectron = new Proxy(mainElectron, {
            get: function (target, name) {
                if (name in target || typeof name === "symbol" || name === "then" || name === "default" || name === "__esModule") return target[name];
                return looseObject({});
            }
        });
        ipcMain.handle = function (channel, handler) { invokeHandlers[channel] = handler; };
        ipcMain.handleOnce = function (channel, handler) {
            invokeHandlers[channel] = function () { delete invokeHandlers[channel]; return handler.apply(this, arguments); };
        };
        ipcMain.removeHandler = function (channel) { delete invokeHandlers[channel]; };

        function ipcEvent() {
            return {
                sender: webContents, senderFrame: looseObject({}), returnValue: undefined,
                reply: function (channel) { webContents.send.apply(webContents, arguments); }
            };
        }
        ipcRenderer.send = function (channel) {
            ipcMain.emit.apply(ipcMain, [channel, ipcEvent()].concat(Array.prototype.slice.call(arguments, 1)));
        };
        ipcRenderer.sendSync = function (channel) {
            var event = ipcEvent();
            ipcMain.emit.apply(ipcMain, [channel, event].concat(Array.prototype.slice.call(arguments, 1)));
            return event.returnValue;
        };
        ipcRenderer.invoke = function (channel) {
            var args = Array.prototype.slice.call(arguments, 1);
            var handler = invokeHandlers[channel];
            if (!handler) return Promise.reject(new Error("No handler registered for '" + channel + "'"));
            return new Promise(function (resolve) { resolve(handler.apply(null, [ipcEvent()].concat(args))); });
        };

        var rendererElectron = {
            ipcRenderer: ipcRenderer,
            remote: Object.assign({}, mainElectron, {
                getCurrentWindow: function () { return mainWindow || proxy; },
                getCurrentWebContents: function () { return webContents; }
            }),
            contextBridge: {
                exposeInMainWorld: function (key, api) { window[key] = api; },
                exposeInIsolatedWorld: function (worldId, key, api) { window[key] = api; }
            },
            webFrame: looseObject({
                insertCSS: insertCss,
                removeInsertedCSS: function (key) { var style = document.getElementById(key); if (style) style.remove(); },
                setZoomFactor: setZoom,
                getZoomFactor: function () { return zoomFactor; },
                executeJavaScript: webContents.executeJavaScript
            }),
            shell: mainElectron.shell
        };

        function builtinRequire(modules) {
            return function (name) {
                name = String(name).replace(/^node:/, "");
                if (name === "electron") return modules;
                if (name.indexOf("electron/") === 0) return modules;
                try { return require(name); }
                catch (e) {
                    // a package bundled with the game
                    return loadModule("/node_modules/" + name, {}, builtinRequire(modules));
                }
            };
        }
        var rendererRequire = builtinRequire(rendererElectron);

        process.type = "browser";
        process.versions.electron = "30.0.0";
        process.execPath = "/game.exe";
        process.resourcesPath = "/resources";
        try {
            loadModule("/" + mainScript, {}, builtinRequire(mainElectron));
        }
        catch (e) {
            console.error("Electron main script: " + (e && e.stack || e));
        }
        // the main script has run; Electron is ready now
        ready = true;
        app.emit("ready", {}, {});
        readyCallbacks.splice(0).forEach(function (resolve) { resolve(); });
    }

    /* ---------- install ---------- */

    // an Electron page or a plain web page has no Node.js of its own
    if (withNode) {
        window.global = window;
        window.require = require;
        window.process = process;
        window.Buffer = Buffer;
        window.nw = nw;
        window.__dirname = "/";
    }
    window.close = function () { bridge.exit(); };
    if (!window.chrome) window.chrome = {};
    if (!window.chrome.runtime) window.chrome.runtime = {reload: function () { location.reload(); }};

    // RPG Maker MV save-list optimization: avoid O(N^2) LZString decompression and
    // DataManager.loadGlobalInfo() re-parsing when drawing 50-100+ save slots.
    window.addEventListener("load", function () {
        if (window.LZString && typeof window.LZString.decompressFromBase64 === "function" && !window.LZString.__winlatorCached) {
            window.LZString.__winlatorCached = true;
            var origDecompress = window.LZString.decompressFromBase64;
            var lzCache = new Map();
            window.LZString.decompressFromBase64 = function (input) {
                if (typeof input === "string" && input.length > 0 && input.length <= FS_TEXT_CACHE_MAX_LEN) {
                    if (lzCache.has(input)) return lzCache.get(input);
                    var out = origDecompress.call(this, input);
                    if (lzCache.size >= 8) lzCache.delete(lzCache.keys().next().value);
                    lzCache.set(input, out);
                    return out;
                }
                return origDecompress.apply(this, arguments);
            };
        }

        if (window.DataManager && typeof window.DataManager.loadGlobalInfo === "function" && !window.DataManager.__winlatorCached) {
            window.DataManager.__winlatorCached = true;
            var origLoadGlobal = window.DataManager.loadGlobalInfo;
            var globalCache = null;
            var globalGen = -1;
            var globalTs = 0;
            var globalMax = -1;

            function clearGlobalCache() {
                globalCache = null;
                globalGen = -1;
            }

            window.DataManager.loadGlobalInfo = function () {
                var now = Date.now();
                // a plugin's maxSavefiles may read game state that is not there
                // yet at boot: then skip the cache, the game's call decides
                var max;
                try { max = typeof this.maxSavefiles === "function" ? this.maxSavefiles() : -1; }
                catch (e) {
                    clearGlobalCache();
                    return origLoadGlobal.apply(this, arguments);
                }
                if (globalCache && globalGen === fsGen && globalMax === max && (now - globalTs) < FS_CACHE_TTL) {
                    return globalCache.slice();
                }
                var res = origLoadGlobal.apply(this, arguments);
                if (Array.isArray(res)) {
                    globalCache = res.slice();
                    globalGen = fsGen;
                    globalMax = max;
                    globalTs = now;
                    return res;
                }
                clearGlobalCache();
                return res;
            };

            if (typeof window.DataManager.saveGlobalInfo === "function") {
                var origSaveGlobal = window.DataManager.saveGlobalInfo;
                window.DataManager.saveGlobalInfo = function () {
                    clearGlobalCache();
                    try { return origSaveGlobal.apply(this, arguments); }
                    finally { clearGlobalCache(); }
                };
            }
            if (window.StorageManager) {
                if (typeof window.StorageManager.save === "function") {
                    var origSave = window.StorageManager.save;
                    window.StorageManager.save = function () {
                        clearGlobalCache();
                        try { return origSave.apply(this, arguments); }
                        finally { clearGlobalCache(); }
                    };
                }
                if (typeof window.StorageManager.remove === "function") {
                    var origRemove = window.StorageManager.remove;
                    window.StorageManager.remove = function () {
                        clearGlobalCache();
                        try { return origRemove.apply(this, arguments); }
                        finally { clearGlobalCache(); }
                    };
                }
            }
        }
    });

    console.log("Winlator HTML5 runtime: " + entryPath);
    if (electronMain && window === window.top) startElectron(electronMain);
})();
