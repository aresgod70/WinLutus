# encoding: utf-8
# Winlator mkxp-z Android compatibility preload shim.
# Loaded before the game's own preload scripts via --conf launcher config.

class File
  class << self
    alias_method :exists?, :exist? unless method_defined?(:exists?)
  end
end

class Dir
  class << self
    alias_method :exists?, :exist? unless method_defined?(:exists?)
  end
end

Object.const_set(:Fixnum, Integer) unless Object.const_defined?(:Fixnum)
Object.const_set(:Bignum, Integer) unless Object.const_defined?(:Bignum)
Object.const_set(:TRUE, true) unless Object.const_defined?(:TRUE)
Object.const_set(:FALSE, false) unless Object.const_defined?(:FALSE)
Object.const_set(:NIL, nil) unless Object.const_defined?(:NIL)

# Ruby 1.9 returned a new string from nil.to_s; Ruby 3 returns one shared
# frozen "". Scripts do text.to_s.clone (clone keeps it frozen) and then
# gsub! the result, which raises FrozenError on Ruby 3.
class NilClass
  def to_s
    String.new("", encoding: Encoding::US_ASCII)
  end
end

# Hash#index(value) was Ruby 1.9's name for Hash#key; Ruby 3 removed it.
class Hash
  alias_method :index, :key unless method_defined?(:index)
end

# Ruby 1.9 (RGSS3) ignored arguments to new for a class without its own
# initialize (Scene_Menu.new(0)); Ruby 3 raises ArgumentError.
if defined?(rgss_main)
  verbose, $VERBOSE = $VERBOSE, nil
  class Object
    private
    def initialize(*_args)
    end
  end
  $VERBOSE = verbose
end

# Ruby 1.8 (RGSS1/2) had String#to_a: the lines of the string, [] if empty.
# Only for those games: it changes what Array(str) and [*str] return.
unless defined?(rgss_main)
  class String
    def to_a
      empty? ? [] : lines
    end unless method_defined?(:to_a)
  end

  # Ruby 1.8 Object#id (= object_id; false 0, true 2, nil 4). Scripts compare
  # "flag.id == animation.id" where flag may be false or nil.
  class Object
    def id
      case self
      when false then 0
      when true then 2
      when nil then 4
      else object_id
      end
    end unless method_defined?(:id)
  end
end

# Ruby 1.8 Thread.critical / Thread.critical=: stop other threads from being
# scheduled. Game scripts run on one thread, so remembering the flag is enough.
class Thread
  class << self
    def critical
      @wl_critical || false
    end unless method_defined?(:critical)

    def critical=(value)
      @wl_critical = value
    end unless method_defined?(:critical=)
  end
end

# Ruby 1.8 strings were byte arrays: str[i] gave an Integer and str[i] = n set
# one byte. Only the cases that raise in Ruby 3 change: str[i] = Integer sets a
# byte, a one-byte string (what str[i] gives now) works as its byte in
# arithmetic, and joining raw bytes with text joins the bytes.
unless defined?(rgss_main)
  module WlByteString
    def []=(*a)
      if a.size == 2 && a[0].is_a?(Integer) && a[1].is_a?(Integer)
        i = a[0] < 0 ? a[0] + bytesize : a[0]
        raise IndexError, "index #{a[0]} out of string" if i < 0 || i >= bytesize
        force_encoding(Encoding::BINARY)
        setbyte(i, a[1] & 0xff)
        return a[1]
      end
      super
    end

    def +(other)
      return getbyte(0) + other if other.is_a?(Integer) && bytesize == 1
      super
    rescue Encoding::CompatibilityError
      b + other.b
    end

    def <<(other)
      super
    rescue Encoding::CompatibilityError
      force_encoding(Encoding::BINARY)
      super(other.b)
    end

    def coerce(other)
      return [other, getbyte(0)] if other.is_a?(Integer) && bytesize == 1
      raise TypeError, "String can't be coerced into #{other.class}"
    end
  end

  class String
    prepend WlByteString

    [:^, :&, :|, :-].each do |op|
      next if method_defined?(op)
      define_method(op) do |other|
        unless other.is_a?(Integer) && bytesize == 1
          raise NoMethodError, "undefined method `#{op}' for #{inspect}:String"
        end
        getbyte(0).send(op, other)
      end
    end
  end
end

# Ruby 1.9's DL library (RGSS3 scripts that call user32/kernel32 through
# DL::CFunc). Ruby 3 has no DL. Function and buffer addresses are fake numbers;
# calls go to the Win32API shim below with buffers passed as Strings, and
# writes to any other address (DLL memory patches) are dropped.
unless Object.const_defined?(:DL)
  module DL
    TYPE_VOID = 0; TYPE_VOIDP = 1; TYPE_CHAR = 2; TYPE_SHORT = 3; TYPE_INT = 4
    TYPE_LONG = 5; TYPE_LONG_LONG = 6; TYPE_FLOAT = 7; TYPE_DOUBLE = 8

    FUNCS = {}
    PTRS = ObjectSpace::WeakMap.new
    @next_addr = 0x10000000

    def self.new_addr
      @next_addr += 0x1000
    end

    def self.dlopen(name = nil, *) Handle.new(name) end

    class Handle
      def initialize(name = nil, *) @name = File.basename(name.to_s).sub(/\.dll\z/i, "") end
      def [](sym)
        addr = DL.new_addr
        FUNCS[addr] = [@name, sym.to_s]
        addr
      end
      alias sym []
      def close() 0 end
    end

    class CFunc
      attr_reader :ptr, :ctype, :name
      def initialize(addr = 0, type = TYPE_VOID, name = nil, *)
        @ptr = addr.to_i; @ctype = type
        @func = FUNCS[@ptr]
        @name = name || (@func && @func[1])
      end
      def call(args = [], *)
        return 0 unless @func
        args = Array(args).map do |x|
          ptr = x.is_a?(CPtr) ? x : (x.is_a?(Integer) && x >= 0x10000000 ? PTRS[x] : nil)
          ptr ? ptr.call_arg : x
        end
        Win32API.new(@func[0], @func[1]).call(*args).to_i
      rescue StandardError
        0
      end
      def to_i() @ptr end
    end

    class CPtr
      def self.malloc(size, *) new(0, size) end
      def self.[](obj) obj.is_a?(CPtr) ? obj : new(obj) end
      def self.to_ptr(obj) self[obj] end

      def initialize(addr = 0, size = 0, *)
        if addr.is_a?(String)
          @str = addr.dup
          @buf = addr.b + "\0".b
        elsif addr.is_a?(Integer) && PTRS[addr]
          @buf = PTRS[addr].instance_variable_get(:@buf)
          @addr = addr
        else
          @buf = "\0".b * size.to_i
        end
      end
      def to_i
        @addr ||= DL.new_addr.tap { |a| PTRS[a] = self }
      end
      alias to_int to_i
      def call_arg() @str || @buf end
      def size() @buf.bytesize end
      def null?() false end
      def free() nil end
      def to_s(len = nil)
        return @buf.byteslice(0, len.to_i) if len
        n = @buf.index("\0".b)
        n ? @buf.byteslice(0, n) : @buf.dup
      end
      alias to_str to_s
      def [](off, len = nil)
        return @buf.getbyte(off.to_i).to_i if len.nil?
        (@buf.byteslice(off.to_i, len.to_i) || "".b).ljust(len.to_i, "\0".b)
      end
      def []=(off, len, val = nil)
        val, len = len, 1 if val.nil?
        bytes = val.is_a?(Integer) ? [val].pack("C") : val.to_s.b
        off = off.to_i; len = [len.to_i, bytes.bytesize].min
        return val if off < 0 || len <= 0
        @buf << "\0".b * (off + len - @buf.bytesize) if off + len > @buf.bytesize
        @buf[off, len] = bytes.byteslice(0, len)
        val
      end
    end
  end
end
# Set by fullscreen scripts only after patching RGSS301.dll, but read outside
# that branch.
Graphics.const_set(:PlaneSpeedUp, false) unless Graphics.const_defined?(:PlaneSpeedUp)

# Windows Ruby splits paths on backslashes too; scripts take the RGSS DLL name
# from Game.ini's "Library=System\RGSS301.dll" this way.
class << File
  alias_method :__wl_basename, :basename
  alias_method :__wl_dirname, :dirname
  def basename(path, *rest)
    path = path.to_path if path.respond_to?(:to_path)
    path = path.tr("\\", "/") if path.is_a?(String) && path.include?("\\")
    __wl_basename(path, *rest)
  end
  def dirname(path, *rest)
    path = path.to_path if path.respond_to?(:to_path)
    path = path.tr("\\", "/") if path.is_a?(String) && path.include?("\\")
    __wl_dirname(path, *rest)
  end
end

# Windows DLL functions (kernel32, user32, winmm, custom Windows .dlls) do not
# exist on Android. Replace Win32API with a pure-Ruby Android shim that implements
# the common calls RPG Maker XP/VX/Ace scripts depend on and returns 0 for the rest.
Object.send(:remove_const, :Win32API) if Object.const_defined?(:Win32API)

class Win32API
  INI_CACHE = {}

  def initialize(dll, func, *_args)
    @dll = dll.to_s.downcase
    @func = func.to_s
  end

  def call(*a)
    return Win32API.tktk_bitmap(@func, a) if @dll =~ TKTK_DLLS
    return Win32API.trgssx(@func, a) if @dll =~ TRGSSX_DLLS
    return Win32API.wfcrypt(@func, a) if @dll =~ WFCRYPT_DLLS
    return Win32API.wfgallery(@func, a) if @dll =~ WFGALLERY_DLLS
    case @func
    when "MultiByteToWideChar"
      cp, _flags, src, src_len, dst, dst_chars = a
      return 0 unless src.is_a?(String)
      raw_bin = src.dup.force_encoding(Encoding::BINARY)
      raw = if src_len.to_i >= 0
              raw_bin.byteslice(0, src_len.to_i) || "".b
            else
              nul = raw_bin.index("\0".b)
              nul ? raw_bin.byteslice(0, nul + 1) : (raw_bin + "\0".b)
            end
      enc = Win32API.codepage_to_encoding(cp.to_i)
      utf16 = raw.force_encoding(enc).encode(Encoding::UTF_16LE, invalid: :replace, undef: :replace)
      chars = utf16.bytesize / 2
      return chars if dst_chars.to_i <= 0 || !dst.is_a?(String)
      copied = Win32API.write_bytes(dst, utf16, dst_chars.to_i * 2)
      copied / 2
    when "WideCharToMultiByte"
      cp, _flags, src, src_chars, dst, dst_bytes = a
      return 0 unless src.is_a?(String)
      raw_bin = src.dup.force_encoding(Encoding::BINARY)
      raw = if src_chars.to_i >= 0
              raw_bin.byteslice(0, src_chars.to_i * 2) || "".b
            else
              idx = raw_bin.bytes.each_slice(2).find_index { |b0, b1| b0 == 0 && (b1 || 0) == 0 }
              idx ? raw_bin.byteslice(0, (idx + 1) * 2) : (raw_bin + "\0\0".b)
            end
      enc = Win32API.codepage_to_encoding(cp.to_i)
      out = raw.force_encoding(Encoding::UTF_16LE).encode(enc, invalid: :replace, undef: :replace)
      return out.bytesize if dst_bytes.to_i <= 0 || !dst.is_a?(String)
      Win32API.write_bytes(dst, out, dst_bytes.to_i)
    when "GetPrivateProfileString", "GetPrivateProfileStringA", "GetPrivateProfileStringW"
      section, key, default, buf, size, file = a
      val = Win32API.ini_value(file.to_s, section.to_s, key.to_s) || default.to_s
      Win32API.write_cstr(buf, val, size)
    when "GetPrivateProfileInt", "GetPrivateProfileIntA", "GetPrivateProfileIntW"
      section, key, default, file = a
      val = Win32API.ini_value(file.to_s, section.to_s, key.to_s)
      val ? val.to_i : default.to_i
    when "WritePrivateProfileString", "WritePrivateProfileStringA", "WritePrivateProfileStringW"
      1
    when "GetCurrentDirectory", "GetCurrentDirectoryA"
      size, buf = a
      dir = (Dir.pwd rescue ".").to_s
      Win32API.write_cstr(buf, dir, size)
    when "GetModuleFileName", "GetModuleFileNameA"
      _mod, buf, size = a
      path = ((Dir.pwd rescue ".") + "/Game.exe").to_s
      Win32API.write_cstr(buf, path, size)
    when "GetAsyncKeyState", "GetKeyState"
      Win32API.key_down?(a[0].to_i) ? -32768 : 0
    when "GetKeyboardState"
      1
    when "FindWindow", "FindWindowA", "FindWindowW", "FindWindowEx", "FindWindowExA",
         "GetActiveWindow", "GetForegroundWindow", "GetDesktopWindow"
      1
    when "GetClientRect", "GetWindowRect"
      buf = a.find { |x| x.is_a?(String) }
      if buf && buf.bytesize >= 16
        w = (Graphics.width rescue 640).to_i
        h = (Graphics.height rescue 480).to_i
        Win32API.write_bytes(buf, [0, 0, w, h].pack("llll"), 16)
      end
      1
    when "SystemParametersInfo", "SystemParametersInfoA", "SystemParametersInfoW"
      if a[0].to_i == 0x30 # SPI_GETWORKAREA
        buf = a.find { |x| x.is_a?(String) }
        if buf && buf.bytesize >= 16
          w = [(Graphics.width rescue 640).to_i, 1920].max
          h = [(Graphics.height rescue 480).to_i, 1080].max
          Win32API.write_bytes(buf, [0, 0, w, h].pack("llll"), 16)
        end
      end
      1
    when "GetSystemMetrics"
      case a[0].to_i
      when 0 then (Graphics.width rescue 640).to_i
      when 1 then (Graphics.height rescue 480).to_i
      else 0
      end
    when "GetCursorPos", "ScreenToClient", "getMouseCursorPos"
      buf = a.find { |x| x.is_a?(String) }
      if buf && buf.bytesize >= 8
        mx = (Input.mouse_x rescue 0).to_i
        my = (Input.mouse_y rescue 0).to_i
        Win32API.write_bytes(buf, [mx, my].pack("ll"), 8)
      end
      1
    when "ShowCursor"
      0
    when "MessageBox", "MessageBoxA", "MessageBoxW"
      print(a[1].to_s) rescue nil
      1
    when "GetTickCount", "timeGetTime"
      (Time.now.to_f * 1000).to_i & 0x7fffffff
    when "Sleep"
      sleep(a[0].to_i / 1000.0) rescue 0
      0
    when "GetUserName", "GetUserNameA"
      buf = a[0]
      name = (System.user_name rescue "Winlator").to_s
      Win32API.write_cstr(buf, name, buf.is_a?(String) ? buf.bytesize : name.bytesize + 1)
      1
    else
      Win32API.log_unhandled(@dll, @func, a)
      0
    end
  end
  alias Call call

  LOGGED = {}

  # Virtual-key state for GetAsyncKeyState: mouse buttons (a finger on the
  # game picture is the mouse on Android) and keys known to the engine.
  def self.key_down?(vk)
    case vk
    when 1
      down = Input.press?(Input::MOUSELEFT)
      if down != @wl_left_down
        @wl_left_down = down
        @wl_left_logs = (@wl_left_logs || 0) + 1
        System.puts("GetAsyncKeyState: left button #{down ? 'down' : 'up'} at #{Input.mouse_x},#{Input.mouse_y}") rescue nil if @wl_left_logs <= 10
      end
      down
    when 2 then Input.press?(Input::MOUSERIGHT)
    when 4 then Input.press?(Input::MOUSEMIDDLE)
    else Input.respond_to?(:pressex?) && vk > 0 && vk < 256 && Input.pressex?(vk)
    end
  rescue StandardError
    false
  end

  # tktk_bitmap.dll (older names hn_rg_bitmap / hn_rx_bitmap): bitmap effects
  # used by many scripts, e.g. HN_Light darkness. Bitmaps come as object_id.
  TKTK_DLLS = /\A(tktk_bitmap|hn_rg_bitmap|hn_rx_bitmap)(\.dll)?\z/
  TKTK_ERROR_ALLOCATE_FAILED = -110002

  def self.tktk_bitmap(func, a)
    case func
    when "BlendBlt"
      dst = bitmap_from_id(a[0])
      src = bitmap_from_id(a[3])
      return -1 unless dst && src
      dst.__wl_blend_blt(a[1].to_i, a[2].to_i, src,
                         Rect.new(a[4].to_i, a[5].to_i, a[6].to_i, a[7].to_i),
                         a[8].to_i, a[9].to_i)
      0
    when "InvertColor"
      bmp = bitmap_from_id(a[0])
      return -1 unless bmp
      bmp.__wl_invert
      0
    when "Blur"
      bmp = bitmap_from_id(a[0])
      return -1 unless bmp
      [a[1].to_i, 1].max.times { bmp.blur }
      0
    when "GetPixelData"
      bmp = bitmap_from_id(a[0])
      return -1 unless bmp && a[1].is_a?(String)
      write_bytes(a[1], swap_red_blue(bmp.raw_data), a[2].to_i)
      0
    when "SetPixelData"
      bmp = bitmap_from_id(a[0])
      return -1 unless bmp && a[1].is_a?(String)
      size = bmp.width * bmp.height * 4
      data = a[1].dup.force_encoding(Encoding::BINARY).byteslice(0, size)
      return -1 if data.bytesize < size
      bmp.raw_data = swap_red_blue(data)
      0
    when "ChangeSize"
      # the game makes a small bitmap and grows it past RGSS's old size
      # limit, which this engine doesn't have
      bmp = bitmap_from_id(a[0])
      w, h = a[1].to_i, a[2].to_i
      return -1 unless bmp && w > 0 && h > 0
      begin
        bmp.dispose
        bmp.send(:initialize, w, h)
        0
      rescue StandardError
        TKTK_ERROR_ALLOCATE_FAILED
      end
    when "PngSaveA"
      bmp = bitmap_from_id(a[1])
      return -1 unless bmp
      begin
        bmp.to_file(a[0].to_s)
        0
      rescue StandardError
        -1
      end
    when "GetAddress"
      0
    else
      log_unhandled("tktk_bitmap", func, a)
      0
    end
  end

  # TRGSSX.dll (RGSS2 bitmap extension): text drawing and sizing, blits and
  # chart shapes. Bitmaps come as [object_id, width, height] packs.
  TRGSSX_DLLS = /\Atrgssx(\.dll)?\z/
  TRGSSX_FS_BOLD = 0x01
  TRGSSX_FS_ITALIC = 0x02
  TRGSSX_FS_SHADOW = 0x10
  TRGSSX_FS_FRAME = 0x20
  TRGSSX_SRCCOPY = 0x00CC0020
  @trgssx_modes = { interpolation: 0, smoothing: 0 }

  def self.trgssx(func, a)
    case func
    when "DllGetVersion"
      175
    when "GetInterpolationMode" then @trgssx_modes[:interpolation]
    when "SetInterpolationMode" then @trgssx_modes[:interpolation] = a[0].to_i; 0
    when "GetSmoothingMode" then @trgssx_modes[:smoothing]
    when "SetSmoothingMode" then @trgssx_modes[:smoothing] = a[0].to_i; 0
    when "DrawTextFastA", "DrawTextNAA", "DrawTextFast", "DrawTextNA"
      bmp = trgssx_bitmap(a[0])
      return -1 unless bmp
      colors = a[8].is_a?(String) ? a[8].unpack("l!4") : [a[8].to_i]
      trgssx_with_font(bmp, a[6], a[7], a[10].to_i, colors[0]) do
        trgssx_call(bmp, :_draw_text, :draw_text, a[1].to_i, a[2].to_i, a[3].to_i, a[4].to_i,
                    trgssx_text(a[5]), a[9].to_i)
      end
      0
    when "GetTextSizeFastA", "GetTextSizeNAA", "GetTextSizeFast", "GetTextSizeNA"
      bmp = trgssx_bitmap(a[0])
      return -1 unless bmp && a[5].is_a?(String)
      rect = trgssx_with_font(bmp, a[2], a[3], a[4].to_i, nil) do
        trgssx_call(bmp, :_text_size, :text_size, trgssx_text(a[1]))
      end
      write_bytes(a[5], [rect.width, rect.height].pack("l!2"), 8)
      0
    when "BlendBlt", "RopBlt", "ClipBlt"
      dst = trgssx_bitmap(a[0])
      src = trgssx_bitmap(a[5])
      return -1 unless dst && src
      x, y, w, h = a[1].to_i, a[2].to_i, a[3].to_i, a[4].to_i
      rect = Rect.new(a[6].to_i, a[7].to_i, w, h)
      if func == "BlendBlt"
        dst.__wl_blend_blt(x, y, src, rect, a[8].to_i, 255)
      else
        dst.fill_rect(x, y, w, h, Color.new(0, 0, 0, 0)) if func == "RopBlt" && a[8].to_i == TRGSSX_SRCCOPY
        dst.blt(x, y, src, rect)
      end
      0
    when "StretchBltR"
      dst = trgssx_bitmap(a[0])
      src = trgssx_bitmap(a[5])
      return -1 unless dst && src
      dst.stretch_blt(Rect.new(a[1].to_i, a[2].to_i, a[3].to_i, a[4].to_i), src,
                      Rect.new(a[6].to_i, a[7].to_i, a[8].to_i, a[9].to_i), a[10].to_i)
      0
    when "SkewBltR"
      dst = trgssx_bitmap(a[0])
      src = trgssx_bitmap(a[3])
      return -1 unless dst && src
      rect = Rect.new(a[4].to_i, a[5].to_i, a[6].to_i, a[7].to_i)
      if dst.respond_to?(:skew_blt)
        dst.skew_blt(a[1].to_i, a[2].to_i, src, rect, a[8].to_i, a[9].to_i)
      else
        dst.blt(a[1].to_i, a[2].to_i, src, rect, a[9].to_i)
      end
      0
    when "DrawPolygon"
      bmp = trgssx_bitmap(a[0])
      return -1 unless bmp && a[1].is_a?(String)
      pts = a[1].unpack("l!*").each_slice(2).first(a[2].to_i)
      trgssx_lines(bmp, pts.each_with_index.map { |pt, i| [pt, pts[(i + 1) % pts.size]] }, a[3].to_i, a[4].to_i)
      0
    when "DrawRegularPolygon", "DrawSpoke"
      bmp = trgssx_bitmap(a[0])
      return -1 unless bmp
      cx, cy = a[1].to_i, a[2].to_i
      pts = trgssx_regular_points(cx, cy, a[3].to_i, a[4].to_i)
      segs = if func == "DrawSpoke"
               pts.map { |pt| [[cx, cy], pt] }
             else
               pts.each_with_index.map { |pt, i| [pt, pts[(i + 1) % pts.size]] }
             end
      trgssx_lines(bmp, segs, a[5].to_i, a[6].to_i)
      0
    when "FillPolygon", "FillRegularPolygon"
      bmp = trgssx_bitmap(a[0])
      return -1 unless bmp
      if func == "FillPolygon"
        return -1 unless a[1].is_a?(String)
        pts = a[1].unpack("l!*").each_slice(2).first(a[2].to_i)
        st, ed = a[3].to_i, a[4].to_i
      else
        pts = trgssx_regular_points(a[1].to_i, a[2].to_i, a[3].to_i, a[4].to_i)
        st, ed = a[5].to_i, a[6].to_i
      end
      trgssx_fill(bmp, pts, st, ed)
      0
    when "SaveToBitmapA", "SaveToBitmap"
      bmp = trgssx_bitmap(a[1])
      return -1 unless bmp
      (bmp.to_file(a[0].to_s) rescue (return -1))
      0
    else
      log_unhandled("trgssx", func, a)
      0
    end
  end

  def self.trgssx_bitmap(info)
    id = info.is_a?(String) ? info.unpack1("l!") : info
    bitmap_from_id(id)
  end

  def self.trgssx_text(text)
    t = text.to_s.dup
    t.force_encoding(Encoding::UTF_8)
    t.valid_encoding? ? t : t.force_encoding(Encoding::Windows_31J).encode(Encoding::UTF_8, invalid: :replace, undef: :replace)
  end

  # the engine's own draw_text/text_size: the script replaces both with
  # versions that call back into this DLL
  def self.trgssx_call(bmp, orig, plain, *args)
    bmp.respond_to?(orig) ? bmp.send(orig, *args) : bmp.send(plain, *args)
  end

  def self.trgssx_color(argb)
    v = argb.to_i & 0xffffffff
    Color.new((v >> 16) & 0xff, (v >> 8) & 0xff, v & 0xff, (v >> 24) & 0xff)
  end

  def self.trgssx_with_font(bmp, name, size, flags, argb)
    f = bmp.font
    saved = [f.name, f.size, f.bold, f.italic, f.color.dup,
             (f.shadow if f.respond_to?(:shadow)), (f.outline if f.respond_to?(:outline))]
    begin
      n = name.is_a?(String) ? name.dup.force_encoding(Encoding::UTF_8).delete("\0") : ""
      f.name = n unless n.empty?
      f.size = size.to_i if size.to_i > 0
      f.bold = (flags & TRGSSX_FS_BOLD) != 0
      f.italic = (flags & TRGSSX_FS_ITALIC) != 0
      frame = (flags & TRGSSX_FS_FRAME) != 0
      f.outline = frame if f.respond_to?(:outline=)
      f.shadow = (flags & TRGSSX_FS_SHADOW) != 0 || (frame && !f.respond_to?(:outline=)) if f.respond_to?(:shadow=)
      f.color = trgssx_color(argb) if argb
      yield
    ensure
      f.name, f.size, f.bold, f.italic, f.color = saved[0], saved[1], saved[2], saved[3], saved[4]
      f.shadow = saved[5] if f.respond_to?(:shadow=) && !saved[5].nil?
      f.outline = saved[6] if f.respond_to?(:outline=) && !saved[6].nil?
    end
  end

  # vertices of a regular polygon, the first one straight up
  def self.trgssx_regular_points(cx, cy, r, n)
    return [] if n < 1
    (0...n).map do |i|
      rad = Math::PI * (360.0 * i / n - 90.0) / 180.0
      [cx + (r * Math.cos(rad)).round, cy + (r * Math.sin(rad)).round]
    end
  end

  # lines of the given pen width, as small rectangles along each segment
  def self.trgssx_lines(bmp, segs, argb, width)
    color = trgssx_color(argb)
    w = [width, 1].max
    half = (w - 1) / 2
    segs.each do |(x0, y0), (x1, y1)|
      dx, dy = x1 - x0, y1 - y0
      steps = [dx.abs, dy.abs, 1].max
      (0..steps).each do |i|
        x = x0 + (dx * i.to_f / steps).round
        y = y0 + (dy * i.to_f / steps).round
        bmp.fill_rect(x - half, y - half, w, w, color)
      end
    end
  end

  # even-odd fill, shaded from st at the centre to ed at the edge
  def self.trgssx_fill(bmp, pts, st, ed)
    return if pts.size < 3
    c0 = trgssx_color(st)
    c1 = trgssx_color(ed)
    cx = pts.sum { |p| p[0] } / pts.size.to_f
    cy = pts.sum { |p| p[1] } / pts.size.to_f
    rmax = pts.map { |x, y| Math.hypot(x - cx, y - cy) }.max
    rmax = 1.0 if rmax < 1.0
    ymin = [pts.map { |p| p[1] }.min, 0].max
    ymax = [pts.map { |p| p[1] }.max, bmp.height - 1].min
    (ymin..ymax).each do |y|
      yc = y + 0.5
      xs = []
      pts.each_with_index do |(x0, y0), i|
        x1, y1 = pts[(i + 1) % pts.size]
        next if (y0 <= yc) == (y1 <= yc)
        xs << x0 + (yc - y0) * (x1 - x0) / (y1 - y0).to_f
      end
      xs.sort!
      xs.each_slice(2) do |xa, xb|
        next unless xb
        xa = [xa.ceil, 0].max
        xb = [xb.floor, bmp.width - 1].min
        x = xa
        while x <= xb
          run = [4, xb - x + 1].min
          t = [Math.hypot(x + run / 2.0 - cx, yc - cy) / rmax, 1.0].min
          col = Color.new(c0.red + (c1.red - c0.red) * t, c0.green + (c1.green - c0.green) * t,
                          c0.blue + (c1.blue - c0.blue) * t, c0.alpha + (c1.alpha - c0.alpha) * t)
          bmp.fill_rect(x, y, run, 1, col)
          x += run
        end
      end
    end
  end

  # wfcrypt.dll: Rijndael-CBC used by some save/data encryption scripts.
  # encrypt/decrypt(data, nb, nk, iv, key, len) work in place and return
  # nonzero on success; encrypt also fills iv with a fresh random value.
  WFCRYPT_DLLS = /\Awfcrypt(\.dll)?\z/

  def self.wfcrypt(func, a)
    data, nb, nk, iv, key, len = a
    return 0 unless data.is_a?(String) && iv.is_a?(String) && key.is_a?(String)
    return 0 unless Android.respond_to?(:wl_rijndael)
    case func
    when "encrypt"
      write_bytes(iv, Random.new.bytes(nb.to_i * 4), nb.to_i * 4)
      Android.wl_rijndael(data, nb.to_i, nk.to_i, iv, key, len.to_i, true) ? 1 : 0
    when "decrypt"
      ok = Android.wl_rijndael(data, nb.to_i, nk.to_i, iv, key, len.to_i, false)
      System.puts("wfcrypt decrypt failed: data #{data.bytesize} len #{len} iv #{iv.bytesize} key #{key.bytesize} nb #{nb} nk #{nk}") rescue nil unless ok
      ok ? 1 : 0
    else
      log_unhandled("wfcrypt", func, a)
      0
    end
  end

  # WFGallery.dll: a CG/music gallery's own data and save encryption, the same
  # Rijndael-CBC as wfcrypt (the script makes the IV), plus MD5/SHA digests:
  # *digest writes lowercase hex + NUL, *hash the raw bytes; nonzero = success.
  WFGALLERY_DLLS = /\Awfgallery(\.dll)?\z/
  WFGALLERY_DIGESTS = { "md5" => "MD5", "sha1" => "SHA1", "sha512" => "SHA512" }

  def self.wfgallery(func, a)
    case func
    when "encrypt", "decrypt"
      data, nb, nk, iv, key, len = a
      return 0 unless data.is_a?(String) && iv.is_a?(String) && key.is_a?(String)
      return 0 unless Android.respond_to?(:wl_rijndael)
      ok = Android.wl_rijndael(data, nb.to_i, nk.to_i, iv, key, len.to_i, func == "encrypt")
      System.puts("wfgallery #{func} failed: data #{data.bytesize} len #{len} iv #{iv.bytesize} key #{key.bytesize} nb #{nb} nk #{nk}") rescue nil unless ok
      ok ? 1 : 0
    when /\A(md5|sha1|sha512)(digest|hash)\z/
      src, out, len = a
      return 0 unless src.is_a?(String) && out.is_a?(String)
      begin
        require "digest"
        algo = Digest.const_get(WFGALLERY_DIGESTS[$1])
      rescue Exception
        log_unhandled("wfgallery", func, a)
        return 0
      end
      bytes = src.b.byteslice(0, len.to_i) || "".b
      result = $2 == "digest" ? algo.hexdigest(bytes) + "\0" : algo.digest(bytes)
      write_bytes(out, result) > 0 ? 1 : 0
    else
      log_unhandled("wfgallery", func, a)
      0
    end
  end

  def self.bitmap_from_id(id)
    obj = ObjectSpace._id2ref(id.to_i) rescue nil
    obj.is_a?(Bitmap) && !obj.disposed? ? obj : nil
  end

  # RGBA (raw_data) <-> BGRA (tktk_bitmap)
  def self.swap_red_blue(data)
    data.unpack("V*").map { |v| (v & 0xff00ff00) | ((v & 0xff) << 16) | ((v >> 16) & 0xff) }.pack("V*")
  end

  def self.log_unhandled(dll, func, args)
    key = dll + "!" + func
    return if LOGGED[key]
    LOGGED[key] = true
    shown = args.map { |x| x.is_a?(String) ? "str(#{x.bytesize})" : x.inspect }.join(", ")
    System.puts("Win32API not handled: #{key}(#{shown}) from #{caller(2, 1).first}") rescue nil
  end

  def self.write_bytes(dst, bytes, max_bytes = nil)
    return 0 unless dst.is_a?(String) && !dst.frozen?
    src = bytes.dup.force_encoding(Encoding::BINARY)
    orig_enc = dst.encoding
    dst.force_encoding(Encoding::BINARY)
    limit = max_bytes ? [src.bytesize, max_bytes, dst.bytesize].min : [src.bytesize, dst.bytesize].min
    dst[0, limit] = src.byteslice(0, limit) if limit > 0
    dst.force_encoding(orig_enc)
    limit
  end

  def self.write_cstr(dst, str, max_size)
    src = str.to_s.dup.force_encoding(Encoding::BINARY)
    cap = [max_size.to_i - 1, 0].max
    s = src.byteslice(0, cap) || "".b
    if dst.is_a?(String) && !dst.frozen?
      orig_enc = dst.encoding
      dst.force_encoding(Encoding::BINARY)
      n = [s.bytesize, dst.bytesize].min
      dst[0, n] = s.byteslice(0, n) if n > 0
      dst.setbyte(n, 0) if dst.bytesize > n
      dst.force_encoding(orig_enc)
      n
    else
      s.bytesize
    end
  end

  def self.codepage_to_encoding(cp)
    case cp
    when 65001 then Encoding::UTF_8
    when 932, 0 then Encoding::Windows_31J
    when 936 then Encoding::GBK
    when 949 then Encoding::CP949
    when 950 then Encoding::Big5
    else Encoding::UTF_8
    end
  end

  def self.ini_value(file, section, key)
    path = file.empty? ? "Game.ini" : file.sub(/^\.[\\\/]/, "")
    INI_CACHE[path] ||= begin
      h = {}
      cur = nil
      File.read(path).force_encoding("UTF-8").each_line do |l|
        l = l.strip
        if l =~ /^\[(.+)\]$/
          cur = $1.downcase
        elsif cur && l.include?("=")
          k, v = l.split("=", 2)
          (h[cur] ||= {})[k.strip.downcase] = v.strip
        end
      end
      h
    rescue StandardError
      {}
    end
    (INI_CACHE[path][section.downcase] || {})[key.downcase]
  end
end

# Fallback for CACAO's IniFile helper (used by エセフルスクリーン(CACAO) when
# WND_SIZE::FILE_INI is set without the separate IniFile script).
unless Object.const_defined?(:IniFile) ||
       ($RGSS_SCRIPTS.is_a?(Array) && $RGSS_SCRIPTS.any? { |s| s.is_a?(Array) && s[3].is_a?(String) && s[3] =~ /\b(?:class|module)\s+IniFile\b/ })
  module IniFile
    def self.read(file, section, key, default = "")
      val = Win32API.ini_value(file.to_s, section.to_s, key.to_s)
      val.nil? ? default : val
    end

    def self.write(_file, _section, _key, _value)
      true
    end
  end
end

# Ensure missing Windows/Japanese font names fall back to an installed CJK font
# instead of mkxp-z's built-in Latin-only Liberation font (which renders CJK as squares).
if defined?(Font)
  class Font
    WINLATOR_CJK_CANDIDATES = [
      "__winlator_cjk__",
      "VL Gothic",
      "VL PGothic",
      "UmePlus Gothic",
      "Noto Sans CJK JP",
      "Noto Sans CJK SC",
      "Noto Sans CJK TC",
      "Noto Sans CJK KR",
      "Droid Sans Fallback"
    ].freeze

    def self.__winlator_cjk_fallback
      return @__winlator_cjk_fallback if defined?(@__winlator_cjk_fallback)
      @__winlator_cjk_fallback = WINLATOR_CJK_CANDIDATES.find { |n| Font.exist?(n) rescue false }
    end

    def self.__winlator_with_cjk_fallback(names)
      fb = __winlator_cjk_fallback
      return names unless fb
      list = names.is_a?(Array) ? names : [names]
      return names if list.any? { |n| n.is_a?(String) && (Font.exist?(n) rescue false) }
      list + [fb]
    end

    class << self
      alias_method :__winlator_orig_default_name=, :default_name=
      def default_name=(names)
        send(:__winlator_orig_default_name=, __winlator_with_cjk_fallback(names))
      end
    end

    alias_method :__winlator_orig_initialize, :initialize
    def initialize(*args)
      if !args.empty? && !args[0].nil?
        args[0] = Font.__winlator_with_cjk_fallback(args[0])
      end
      __winlator_orig_initialize(*args)
    end

    alias_method :__winlator_orig_name=, :name=
    def name=(names)
      send(:__winlator_orig_name=, Font.__winlator_with_cjk_fallback(names))
    end
  end

  begin
    Font.default_name = Font.default_name
  rescue StandardError
    nil
  end
end

# Audio packed into Data/ by a common audio encryption script is written out
# as Audio/<name>.tmp before each play. In a zipped game that folder is not on
# disk, and the engine's file list never sees files made after startup. Play
# the packed file from Data/ instead: the engine finds it with any extension.
module WlDataAudio
  @found = {}

  def self.redirect(path, exts)
    return false unless path.is_a?(String) && !path.frozen? && exts.is_a?(Array)
    p = path.tr("\\", "/")
    return false if p =~ /\A(?:\.\/)?Data\//i
    key = p.downcase
    hit = @found[key]
    if hit.nil?
      hit = exts.any? { |ext| packed?("Data/" + p + ext.to_s) }
      @found[key] = hit
      System.puts("Packed audio played from Data/: #{p}") rescue nil if hit && @found.size <= 3
    end
    return false unless hit
    path.replace("Data/" + p)
    true
  end

  def self.packed?(name)
    return true if File.file?(name)
    WlZipFs::RAW_LOAD_DATA.call(name, true)
    true
  rescue StandardError
    false
  end
end

# Ruby 1.8/1.9 script compatibility rewrites before game scripts execute:
# 1. WF-RGSS (RPG Maker XP/VX) checks `defined? BasicObject` to detect VX Ace,
#    which is always true on Ruby 3.x and causes ICON-EX / Main to call rgss_main.
#    Rewrite that check to `defined? rgss_main` on RGSS1/2, neutralize Ruby 1.8
#    `$! = nil` (read-only in Ruby 3), and adapt WFInput byte indexing on Strings.
# 2. Ruby 1.9 only warned about a begin/def body with else but no rescue; Ruby 3
#    refuses to compile it. Give such an else the rescue that re-raises, which
#    keeps the old meaning: the else part runs when nothing was raised.
if $RGSS_SCRIPTS.is_a?(Array) && defined?(RubyVM::InstructionSequence)
  is_rgss1_or_2 = !defined?(rgss_main)
  $RGSS_SCRIPTS.each do |script|
    next unless script.is_a?(Array) && script[3].is_a?(String)
    code = script[3]
    if is_rgss1_or_2
      if code.include?("def rpgvxace?") && code.include?("BasicObject")
        code = code.gsub(/(def\s+rpgvxace\?\s*\r?\n\s*)defined\?\s*\(?\s*BasicObject\s*\)?/, '\1defined?(rgss_main)')
      end
      if code.include?("$!")
        code = code.gsub(/\$!\s*=\s*nil\b/, 'nil')
      end
      if code.include?("@@keyboard") && code.include?("@@old_keyboard")
        code = code.gsub(/(@@(?:old_)?keyboard\s*\[[^\]\r\n]+\])(?=\s*(?:>=|<=|==|!=|<|>|&))/, '(\1.getbyte(0) || 0)')
      end
    end
    if code.include?("def self.load_file(path, exts)") && code.include?('write_file(path + ".tmp"')
      code = code.sub(/(def\s+self\.load_file\(path,\s*exts\)[ \t]*\r?\n)/) { $1 + "      return if WlDataAudio.redirect(path, exts)\n" }
    end
    if code.include?("@@")
      stack = []
      changed_cvar = false
      rows = code.split("\n", -1).map do |line|
        stripped = line.lstrip
        if stripped.start_with?("#") || stripped.empty?
          line
        else
          if stack.none? { |t| t == :class_or_mod } && line.include?("@@")
            rewritten = line.gsub(/(?<![@\w])@@([A-Za-z_]\w*)/, '$__winlator_tcv_\1')
            if rewritten != line
              line = rewritten
              changed_cvar = true
            end
          end
          s = stripped.sub(/\s+#.*$/, "")
          if s =~ /^end\b/
            stack.pop
          elsif s =~ /^(?:class\s+(?!<<)|module\s+)/ && s !~ /;\s*end\s*$/
            stack.push(:class_or_mod)
          elsif (s =~ /^(?:class\s*<<|def\s|for\b|while\b|until\b)/ ||
                 s =~ /^(?:[\w@$.,\[\]\s]+=\s*)?(?:if|unless|case|begin)\b/ ||
                 s =~ /\bdo\b(?:\s*\|[^|]*\|)?\s*$/) && s !~ /(?:\b|;\s*)end\s*$/
            stack.push(:other)
          end
          line
        end
      end
      code = rows.join("\n") if changed_cvar
    end
    20.times do
      begin
        RubyVM::InstructionSequence.compile(code)
        break
      rescue SyntaxError => e
        lines = e.message.scan(/:(\d+): else without rescue is useless/).flatten.map(&:to_i).uniq
        rows = code.split("\n", -1)
        changed = false
        lines.each do |n|
          row = rows[n - 1]
          next unless row && row =~ /\belse\b/
          rows[n - 1] = row.sub(/\belse\b/, 'rescue ::Exception; raise; else')
          changed = true
        end
        # Ruby 1.8 regexps matched bytes: /[\x7F-\xBF]/ is not valid UTF-8 in
        # Ruby 3. Read such escapes as the characters U+0080..U+00FF.
        e.message.scan(/:(\d+): invalid multibyte escape/).flatten.map(&:to_i).uniq.each do |n|
          row = rows[n - 1]
          next unless row
          fixed = row.gsub(/(?<!\\)((?:\\\\)*)\\x([89A-Fa-f][0-9A-Fa-f])/) { "#{$1}\\u00#{$2.upcase}" }
          next if fixed == row
          rows[n - 1] = fixed
          changed = true
        end
        # Ruby 1.8 compiled next/break/redo outside a block (a method body)
        # and raised LocalJumpError only if that line ran; Ruby 3 refuses
        # the whole script. Raise the same error at that point instead.
        e.message.scan(/:(\d+): Invalid (next|break|redo)\b/).uniq.each do |n, word|
          row = rows[n.to_i - 1]
          next unless row
          fixed = row.sub(/(?<![.:\w])#{word}\b(?!\?|!)/) { "raise(LocalJumpError, \"unexpected #{word}\")" }
          next if fixed == row
          rows[n.to_i - 1] = fixed
          changed = true
        end
        break unless changed
        code = rows.join("\n")
      end
    end
    script[3] = code unless code.equal?(script[3])
  end
end

# Say in the log why a game ends: an exit call from a script, or the error that
# stopped it. Closing the window raises SystemExit with a blank message.
module Kernel
  alias_method :__winlator_exit, :exit
  def exit(*args)
    System.puts("Script called exit(#{args.map(&:inspect).join(', ')}) from #{caller(1, 3).join(' <- ')}") rescue nil
    __winlator_exit(*args)
  end
  module_function :exit
end

at_exit do
  e = $!
  if e && !(e.is_a?(SystemExit) && e.message.strip.empty?)
    System.puts("Game ended by #{e.class}: #{e.message} at #{(e.backtrace || []).first(5).join(' <- ')}") rescue nil
  end
end

# Zipped games: data is mounted from the .zip in the engine, but Ruby's
# File/Dir only see the real folder next to it (Game.ini, saves). Scripts
# that read their own files with File.open, File.read, FileTest or
# Dir.glob would miss them, so fall back to the zip when the real file
# does not exist. Only entries that come from the zip are used, never RTP.
begin
  require "stringio"
rescue LoadError
end

module WlZipFs
  # the engine's own load_data; some games replace it with one that takes
  # a single argument
  RAW_LOAD_DATA = Kernel.method(:load_data)

  def self.enabled?
    @enabled = !!(defined?(StringIO) && defined?(Android) &&
                  Android.respond_to?(:wl_zip_lookup) && Android.respond_to?(:wl_zip_list)) if @enabled.nil?
    @enabled
  end

  # the game folder the engine started in
  def self.base
    @base ||= (Dir.pwd rescue nil)
  end

  # current folder relative to the game folder ("" there), nil outside it
  def self.cwd_rel
    cwd = (Dir.pwd rescue nil)
    b = base
    return nil unless cwd && b
    return "" if cwd == b
    cwd.start_with?(b + "/") ? cwd[(b.size + 1)..-1] : nil
  end

  # path relative to the game folder, or nil for paths elsewhere
  def self.rel(path)
    return nil unless path.is_a?(String) || path.respond_to?(:to_path)
    p = (path.respond_to?(:to_path) ? path.to_path : path).tr("\\", "/")
    b = base
    if p.start_with?("/") || p =~ /\A[A-Za-z]:/
      return nil unless b && p.start_with?(b + "/")
      p = p[(b.size + 1)..-1]
    else
      prefix = cwd_rel
      return nil unless prefix
      p = prefix + "/" + p unless prefix.empty?
    end
    parts = []
    p.split("/").each do |part|
      next if part.empty? || part == "."
      if part == ".."
        return nil if parts.empty?
        parts.pop
      else
        parts << part
      end
    end
    parts.empty? ? nil : parts.join("/")
  end

  # [resolved, is_dir] for an entry in the zip, else nil
  def self.lookup(path)
    return nil unless enabled?
    r = rel(path)
    return nil unless r
    Android.wl_zip_lookup(r) rescue nil
  end

  # time for files that are only in the zip: the zip's own date (the game
  # zip sits next to its work folder), so files saved later are newer
  def self.time
    @time ||= begin
      zip = base.to_s + ".zip"
      File.__wl_real_exist?(zip) ? File.__wl_real_mtime(zip) : Time.at(0)
    rescue StandardError
      Time.at(0)
    end
  end

  def self.file(path)
    res = lookup(path)
    res && !res[1] ? res[0] : nil
  end

  def self.dir?(path)
    res = lookup(path)
    res ? res[1] : false
  end

  def self.read(path)
    name = file(path)
    return nil unless name
    data = begin
             RAW_LOAD_DATA.call("__wlzip/" + name, true) || "".b # nil for an empty file
           rescue StandardError => e
             note("zip read failed: #{name}: #{e.class}: #{e.message}")
             nil
           end
    note("read from zip: #{name} (#{data.bytesize} bytes)") if data
    data && data.dup.force_encoding(Encoding::BINARY)
  end

  def self.list(dir)
    return [] unless enabled?
    (Android.wl_zip_list(dir) rescue nil) || []
  end

  def self.text_mode(mode, opts)
    m = mode.is_a?(String) ? mode : (opts[:mode] || "r").to_s
    return nil if mode.is_a?(Integer) || m =~ /[wa+]/
    binary = m.include?("b") || opts[:binmode]
    enc = (m[/:([^:]+)/, 1] || opts[:encoding] || opts[:external_encoding]).to_s
    bom = !!(enc =~ /\Abom\|/i)
    enc = enc.sub(/\Abom\|/i, "")
    [binary, enc.empty? ? nil : enc, bom]
  end

  # StringIO for a zip file opened for reading, or nil to use the real File
  def self.open_io(name, mode = nil, opts = {})
    return nil unless enabled?
    tm = text_mode(mode, opts)
    return nil unless tm
    real = (name.respond_to?(:to_path) ? name.to_path : name)
    return nil if !real.is_a?(String) || File.__wl_real_exist?(real)
    data = read(real)
    unless data
      note("not in folder or zip: #{real}")
      return nil
    end
    binary, enc, bom = tm
    unless binary
      data.force_encoding(enc ? (Encoding.find(enc.to_s) rescue Encoding::UTF_8) : Encoding.default_external)
      data = data.byteslice(3..-1).force_encoding(data.encoding) if bom && data.b.start_with?("\xEF\xBB\xBF".b)
    end
    io = StringIO.new(data, "r")
    io.instance_variable_set(:@__wl_path, real)
    io.extend(FileLike)
  end

  # File methods games call on an open file (the save screen compares
  # file.mtime of each save); a file read from the zip has the zip's date
  module FileLike
    def path; @__wl_path; end
    alias_method :to_path, :path
    def mtime; WlZipFs.time; end
    def atime; WlZipFs.time; end
    def ctime; WlZipFs.time; end
    def flock(*); 0; end
    def chmod(*); 0; end
  end

  # A file written into a folder that exists only in the zip (Save/,
  # Audio/SE/): create that folder on disk first. Games check it with
  # File.exist?, which sees the zip, and skip their own mkdir.
  def self.prepare_write(name, mode = nil, opts = {})
    return unless enabled?
    m = mode.nil? ? (opts[:mode] || "r") : mode
    writes = m.is_a?(Integer) ? (m & (File::WRONLY | File::RDWR | File::CREAT)) != 0 : m.to_s =~ /[wa+]/
    return unless writes
    real = name.respond_to?(:to_path) ? name.to_path : name
    return unless real.is_a?(String)
    dir = real.tr("\\", "/").sub(%r{/+[^/]*\z}, "")
    return if dir == real.tr("\\", "/") || dir.empty? || File.__wl_real_directory?(dir)
    return unless dir?(dir)
    path = dir.start_with?("/") ? "/" : ""
    dir.split("/").each do |part|
      next if part.empty? || part == "."
      path = path.empty? || path == "/" ? path + part : path + "/" + part
      Dir.mkdir(path) unless File.__wl_real_directory?(path)
    end
    note("created folder from zip: #{dir}")
  rescue StandardError => e
    note("could not create #{dir}: #{e.class}: #{e.message}")
  end

  # a few log lines for files a game could not find
  def self.note(msg)
    @notes = (@notes || 0) + 1
    System.puts("ZipFs: " + msg) rescue nil if @notes <= 30
  end

  def self.with_io(io)
    return io unless block_given?
    begin
      yield io
    ensure
      io.close unless io.closed?
    end
  end

  # glob in the zip for a relative pattern; returns relative names
  def self.glob(pattern, flags)
    out = []
    walk("", pattern.split("/").reject(&:empty?), flags, out)
    out
  end

  def self.join(base, name)
    base.empty? ? name : base + "/" + name
  end

  def self.walk(base, comps, flags, out)
    return if comps.empty?
    c = comps[0]
    rest = comps[1..-1]
    if c == "**"
      walk(base, rest, flags, out)
      list(base).each { |n, d| walk(join(base, n), comps, flags, out) if d }
    elsif c == "." || c == ".."
      walk(c == "." ? base : join(base, c), rest, flags, out)
    elsif c !~ /[*?\[{]/
      res = (Android.wl_zip_lookup(join(base, c)) rescue nil)
      return unless res
      name = res[0]
      if rest.empty?
        out << name
      elsif res[1]
        walk(name, rest, flags, out)
      end
    else
      fl = File::FNM_CASEFOLD | File::FNM_EXTGLOB | (flags & File::FNM_DOTMATCH)
      list(base).each do |n, d|
        next unless File.fnmatch(c, n, fl)
        if rest.empty?
          out << join(base, n)
        elsif d
          walk(join(base, n), rest, flags, out)
        end
      end
    end
  end
end
WlZipFs.base # remember the game folder before any chdir

class << File
  alias_method :__wl_real_exist?, :exist?
  alias_method :__wl_real_file?, :file?
  alias_method :__wl_real_directory?, :directory?
  alias_method :__wl_real_size, :size
  alias_method :__wl_real_open, :open
  alias_method :__wl_real_read, :read
  alias_method :__wl_real_binread, :binread
  alias_method :__wl_real_readlines, :readlines
  alias_method :__wl_real_foreach, :foreach

  def exist?(name)
    __wl_real_exist?(name) || !WlZipFs.lookup(name).nil?
  end
  alias_method :exists?, :exist?

  def file?(name)
    __wl_real_file?(name) || (!__wl_real_exist?(name) && !WlZipFs.file(name).nil?)
  end

  def directory?(name)
    __wl_real_directory?(name) || (!__wl_real_exist?(name) && WlZipFs.dir?(name))
  end

  def size(name)
    return __wl_real_size(name) if __wl_real_exist?(name)
    data = WlZipFs.read(name)
    data ? data.bytesize : __wl_real_size(name)
  end

  def size?(name)
    s = (size(name) rescue nil)
    s && s > 0 ? s : nil
  end

  # games compare save times (File.mtime of a save that is still in the zip)
  [:mtime, :atime, :ctime].each do |m|
    alias_method :"__wl_real_#{m}", m
    define_method(m) do |name|
      return send(:"__wl_real_#{m}", name) if __wl_real_exist?(name) || WlZipFs.lookup(name).nil?
      WlZipFs.time
    end
  end

  def write(name, *args, **opts)
    WlZipFs.prepare_write(name, opts[:mode] || "w", opts)
    super
  end

  def binwrite(name, *args, **opts)
    WlZipFs.prepare_write(name, opts[:mode] || "wb", opts)
    super
  end

  def open(name, mode = nil, *rest, **opts, &block)
    io = WlZipFs.open_io(name, mode, opts)
    return WlZipFs.with_io(io, &block) if io
    WlZipFs.prepare_write(name, mode, opts)
    args = mode.nil? ? [name] : [name, mode]
    __wl_real_open(*args, *rest, **opts, &block)
  end

  def read(name, *args, **opts)
    io = WlZipFs.open_io(name, opts[:mode] || "r", opts)
    if io
      len, off = args
      io.seek(off) if off
      return len ? io.read(len) : io.read
    end
    __wl_real_read(name, *args, **opts)
  end

  def binread(name, *args)
    io = WlZipFs.open_io(name, "rb")
    if io
      len, off = args
      io.seek(off) if off
      return len ? io.read(len) : io.read
    end
    __wl_real_binread(name, *args)
  end

  def readlines(name, *args, **opts)
    io = WlZipFs.open_io(name, "r", opts)
    return io.readlines(*args) if io
    __wl_real_readlines(name, *args, **opts)
  end

  def foreach(name, *args, **opts, &block)
    io = WlZipFs.open_io(name, "r", opts)
    if io
      return io.each_line(*args) unless block
      io.each_line(*args, &block)
      return nil
    end
    __wl_real_foreach(name, *args, **opts, &block)
  end
end

module FileTest
  class << self
    def exist?(name) File.exist?(name) end
    alias_method :exists?, :exist?
    def file?(name) File.file?(name) end
    def directory?(name) File.directory?(name) end
    def size(name) File.size(name) end
    def size?(name) File.size?(name) end
  end
end

module Kernel
  alias_method :__wl_real_kernel_open, :open
  private :__wl_real_kernel_open

  def open(name, *args, **opts, &block)
    if name.is_a?(String) && !name.start_with?("|")
      io = WlZipFs.open_io(name, args[0], opts)
      return WlZipFs.with_io(io, &block) if io
    end
    __wl_real_kernel_open(name, *args, **opts, &block)
  end
  private :open
end

class << Dir
  alias_method :__wl_real_glob, :glob
  alias_method :__wl_real_entries, :entries
  alias_method :__wl_real_exist?, :exist?

  def glob(pattern, flags = 0, base: nil, sort: true, &block)
    real = base ? __wl_real_glob(pattern, flags, base: base, sort: sort) : __wl_real_glob(pattern, flags, sort: sort)
    if WlZipFs.enabled? && base.nil?
      seen = {}
      real.each { |r| seen[r.downcase] = true }
      Array(pattern).each do |pat|
        pat = pat.to_s
        cwd = (Dir.pwd rescue nil)
        prefix = (cwd && pat.tr("\\", "/").start_with?(cwd + "/")) ? cwd + "/" : ""
        rel = WlZipFs.rel(pat)
        next unless rel
        WlZipFs.glob(rel, flags).each do |m|
          full = prefix + m
          next if seen[full.downcase]
          seen[full.downcase] = true
          real << full
        end
      end
      real.sort! if sort
    end
    return real unless block
    real.each(&block)
    nil
  end

  def [](*patterns, base: nil, sort: true)
    glob(patterns.flatten, 0, base: base, sort: sort)
  end

  def exist?(name)
    __wl_real_exist?(name) || WlZipFs.dir?(name)
  end
  alias_method :exists?, :exist?

  def entries(name, **opts)
    real = __wl_real_exist?(name) ? __wl_real_entries(name, **opts) : nil
    extra = []
    dir = nil
    if WlZipFs.enabled?
      d = name.to_s.tr("\\", "/").sub(/\A(\.\/)+/, "").sub(/\/+\z/, "")
      if d.empty? || d == "." || d == (Dir.pwd rescue nil)
        dir = ""
      elsif (dirres = WlZipFs.lookup(d)) && dirres[1]
        dir = dirres[0]
      end
      extra = WlZipFs.list(dir).map(&:first) if dir
    end
    # an empty folder in the zip lists as just . and ..
    return __wl_real_entries(name, **opts) if real.nil? && dir.nil?
    out = real || [".", ".."]
    seen = {}
    out.each { |e| seen[e.downcase] = true }
    extra.each { |e| out << e unless seen[e.downcase] }
    out
  end

  def children(name, **opts)
    entries(name, **opts) - [".", ".."]
  end

  def each_child(name, **opts, &block)
    return children(name, **opts).each unless block
    children(name, **opts).each(&block)
    nil
  end

  def foreach(name, **opts, &block)
    return entries(name, **opts).each unless block
    entries(name, **opts).each(&block)
    nil
  end
end
# When a game shows its own error box from inside a rescue, log the
# exception it caught, which the box itself usually leaves out.
module Kernel
  [:msgbox, :print, :p].each do |m|
    next unless method_defined?(m, false) || private_method_defined?(m, false)
    real = "__wl_real_#{m}"
    next if private_method_defined?(real) || method_defined?(real)
    alias_method real, m
    define_method(m) do |*args, &blk|
      err = $!
      if err && !err.equal?($wl_logged_error)
        $wl_logged_error = err
        System.puts("Shown after #{err.class}: #{err.message} at #{(err.backtrace || []).first(6).join(' <- ')}") rescue nil
      end
      send(real, *args, &blk)
    end
    private m
  end
end
# save_data writes through the engine: give it the folder as well
module Kernel
  unless private_method_defined?(:__wl_save_data) || method_defined?(:__wl_save_data)
    alias_method :__wl_save_data, :save_data
    def save_data(obj, name, *rest)
      WlZipFs.prepare_write(name, "wb")
      __wl_save_data(obj, name, *rest)
    end
    module_function :save_data
  end
end

# Launchers that run bundled games chdir into the game's folder and load it
# from there. The engine reads files relative to the current folder, but its
# file list cache still holds the old folder, so rebuild it on every change.
class << Dir
  unless method_defined?(:__wl_real_chdir)
    alias_method :__wl_real_chdir, :chdir

    def chdir(*args, &blk)
      before = Dir.pwd
      __wl_chdir_into_zip(args.first) unless args.empty?
      return __wl_chdir_done(before, __wl_real_chdir(*args)) unless blk
      r = __wl_real_chdir(*args) do |*bargs|
        __wl_chdir_done(before, nil)
        blk.call(*bargs)
      end
      __wl_chdir_done(nil, r)
    end

    # A zipped game has only the work folder on disk: create a folder the
    # game changes into, if it exists in the zip, so the change can succeed.
    def __wl_chdir_into_zip(target)
      return unless WlZipFs.enabled?
      t = target.respond_to?(:to_path) ? target.to_path : target
      return unless t.is_a?(String) && !File.__wl_real_directory?(t)
      return unless WlZipFs.dir?(t)
      path = ""
      t.tr("\\", "/").split("/").each do |part|
        next if part.empty?
        path = path.empty? ? (t.start_with?("/") ? "/" + part : part) : path + "/" + part
        Dir.mkdir(path) unless File.__wl_real_directory?(path)
      end
    rescue StandardError => e
      System.puts("Could not create #{target}: #{e.class}: #{e.message}") rescue nil
    end

    def __wl_chdir_done(before, result)
      unless before && Dir.pwd == before
        begin
          if WlZipFs.enabled? && Android.respond_to?(:wl_zip_chroot)
            sub = WlZipFs.cwd_rel
            Android.wl_zip_chroot(sub) if sub
          end
          System.reload_cache
          System.puts("Folder changed to #{Dir.pwd}, file cache rebuilt") rescue nil
        rescue StandardError => e
          System.puts("File cache rebuild failed: #{e.class}: #{e.message}") rescue nil
        end
      end
      result
    end
  end
end

# A game can name a font from its Fonts/ folder that has (almost) no glyph
# outlines. RPG Maker XP/VX never load that folder, so on Windows such a name
# is simply missing and the next name in the list is used; mkxp-z loads the
# folder for every version and would draw blank text. Treat such fonts as
# missing.
module WlBlankFonts
  def self.names
    @names ||= begin
      found = []
      files = (Dir.glob("Fonts/*") rescue []) + (Dir.glob("fonts/*") rescue [])
      files.uniq.each do |f|
        next unless f =~ /\.(ttf|otf)\z/i
        data = (File.binread(f) rescue nil)
        found.concat(blank_families(data)) if data
      end
      System.puts("Fonts without glyphs, treated as missing: #{found.uniq.join(', ')}") rescue nil unless found.empty?
      found.map(&:downcase).uniq
    end
  end

  def self.blank?(name)
    name.is_a?(String) && names.include?(name.downcase)
  end

  # family names of a TrueType font whose glyphs are nearly all empty
  def self.blank_families(d)
    return [] if d.bytesize < 12
    tables = {}
    d.byteslice(4, 2).unpack1("n").times do |i|
      tag, _sum, off, len = d.byteslice(12 + 16 * i, 16).unpack("a4NNN")
      tables[tag] = [off, len]
    end
    return [] unless tables["glyf"] && tables["loca"] && tables["maxp"] && tables["head"] && tables["name"]
    glyphs = d.byteslice(tables["maxp"][0] + 4, 2).unpack1("n")
    return [] if glyphs < 100
    long = d.byteslice(tables["head"][0] + 50, 2).unpack1("n") != 0
    loca = d.byteslice(tables["loca"][0], (glyphs + 1) * (long ? 4 : 2)).unpack(long ? "N*" : "n*")
    outlined = (0...glyphs).count { |i| loca[i + 1].to_i > loca[i].to_i }
    return [] if outlined * 50 > glyphs # more than 2% have shapes
    off = tables["name"][0]
    _fmt, count, strings = d.byteslice(off, 6).unpack("nnn")
    count.times.map do |j|
      pid, _eid, _lid, nid, len, o = d.byteslice(off + 6 + 12 * j, 12).unpack("n6")
      next unless [1, 4, 16].include?(nid)
      raw = d.byteslice(off + strings + o, len)
      (pid == 0 || pid == 3) ? raw.force_encoding("UTF-16BE").encode("UTF-8") : raw.force_encoding("ISO-8859-1").encode("UTF-8")
    end.compact.uniq
  rescue StandardError
    []
  end

  def self.filter(names)
    list = names.is_a?(Array) ? names : [names]
    kept = list.reject { |n| blank?(n) }
    return names if kept.size == list.size
    kept.empty? ? (Font.__winlator_cjk_fallback || names) : (names.is_a?(Array) ? kept : kept.first)
  end
end

if defined?(Font)
  class Font
    class << self
      alias_method :__wl_blank_exist?, :exist?
      def exist?(name)
        return false if WlBlankFonts.blank?(name)
        __wl_blank_exist?(name)
      end

      alias_method :__wl_blank_default_name=, :default_name=
      def default_name=(names)
        send(:__wl_blank_default_name=, WlBlankFonts.filter(names))
      end
    end

    alias_method :__wl_blank_initialize, :initialize
    def initialize(*args)
      args[0] = WlBlankFonts.filter(args[0]) if !args.empty? && !args[0].nil?
      __wl_blank_initialize(*args)
    end

    alias_method :__wl_blank_name=, :name=
    def name=(names)
      send(:__wl_blank_name=, WlBlankFonts.filter(names))
    end
  end

  begin
    Font.default_name = Font.default_name
  rescue StandardError
    nil
  end
end
