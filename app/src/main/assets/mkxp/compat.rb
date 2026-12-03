# Winlator mkxp-z Ruby 1.8/1.9 compatibility preload shim.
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
