;; wasm-as --enable-gc --enable-reference-types --enable-exception-handling --enable-tail-call --enable-multivalue objects.wat -o objects.wasm
(module
  (type $node (struct (field $value (mut i32)) (field $next (mut (ref null $node)))))
  (type $numbers (array (mut i64)))
  (type $unary (func (param i32) (result i32)))
  (type $wide (func (param i32 i32 i32 i32 i32 i32 i32 i32) (result i32)))
  (import "env" "host" (func $host (type $unary)))
  (tag $error (param i32 (ref null $node)))
  (tag $other (param i64))
  (global $kept (mut (ref null $node)) (ref.null $node))
  (global $count (mut i32) (i32.const 0))
  (elem declare func $host $double $sum $count_down)

  (func $node (param $value i32) (param $next (ref null $node)) (result (ref $node))
    (struct.new $node (local.get $value) (local.get $next)))

  ;; Makes garbage.
  (func $churn (export "churn") (param $count i32) (result i32)
    (loop $again
      (drop (call $node (local.get $count) (ref.null $node)))
      (drop (array.new $numbers (i64.const -1) (i32.const 40)))
      (br_if $again (local.tee $count (i32.sub (local.get $count) (i32.const 1)))))
    (i32.const 0))

  ;; Every frame holds a node of its own while the ones inside it allocate.
  (func $nest (export "nest") (param $depth i32) (result i32)
    (local $mine (ref null $node))
    (local $numbers (ref null $numbers))
    (local $extra i32)
    (local.set $mine (call $node (local.get $depth) (global.get $kept)))
    (local.set $numbers (array.new $numbers (i64.extend_i32_u (local.get $depth)) (i32.const 3)))
    (global.set $kept (call $node (i32.const 1) (local.get $mine)))
    (if (local.get $depth)
      (then (local.set $extra (call $nest (i32.sub (local.get $depth) (i32.const 1))))))
    (drop (call $churn (i32.const 2)))
    (i32.add
      (local.get $extra)
      (i32.add
        (struct.get $node $value (local.get $mine))
        (i32.wrap_i64 (array.get $numbers (local.get $numbers) (i32.const 2))))))

  ;; Holds nodes in locals, in arguments and in a loop's registers while the host does what it likes.
  (func (export "hold_around_host") (param $count i32) (result i32)
    (local $mine (ref null $node))
    (local $sum i32)
    (local.set $mine (call $node (i32.const 1000) (ref.null $node)))
    (loop $again
      (local.set $mine (call $node (local.get $count) (local.get $mine)))
      (local.set $sum (i32.add (local.get $sum) (call $host (local.get $count))))
      (local.set $sum (i32.add (local.get $sum) (struct.get $node $value (local.get $mine))))
      (br_if $again (local.tee $count (i32.sub (local.get $count) (i32.const 1)))))
    (loop $walk
      (local.set $sum (i32.add (local.get $sum) (struct.get $node $value (local.get $mine))))
      (br_if $walk (i32.eqz (ref.is_null (local.tee $mine (struct.get $node $next (local.get $mine)))))))
    (local.get $sum))

  ;; Nothing exports the global, but a host can look it up.
  (func (export "count_around_host") (param $value i32) (result i32)
    (global.set $count (local.get $value))
    (drop (call $host (i32.const 0)))
    (global.get $count))

  (func (export "sum_kept") (result i32)
    (local $node (ref null $node))
    (local $sum i32)
    (local.set $node (global.get $kept))
    (block $end
      (loop $walk
        (br_if $end (ref.is_null (local.get $node)))
        (local.set $sum (i32.add (local.get $sum) (struct.get $node $value (local.get $node))))
        (local.set $node (struct.get $node $next (local.get $node)))
        (br $walk)))
    (local.get $sum))

  ;; Lengths on both sides of where arrays get words of their own, and packed elements whose stored words have more bits.
  (type $bytes (array (mut i8)))
  (type $shorts (sub (array (mut i16))))
  (func (export "arrays") (param $length i32) (param $index i32) (param $value i32) (result i32)
    (local $bytes (ref null $bytes))
    (local $shorts (ref null $shorts))
    (local $any anyref)
    (local.set $bytes (array.new $bytes (i32.const -3) (local.get $length)))
    (local.set $shorts (array.new_default $shorts (local.get $length)))
    (array.set $bytes (local.get $bytes) (local.get $index) (local.get $value))
    (array.set $shorts (local.get $shorts) (local.get $index) (local.get $value))
    (local.set $any (local.get $shorts))
    (i32.add
      (i32.add
        (i32.mul (array.get_s $bytes (local.get $bytes) (local.get $index)) (i32.const 3))
        (i32.mul (array.get_u $bytes (local.get $bytes) (local.get $index)) (i32.const 1000)))
      (i32.add
        (i32.add
          (i32.mul (array.get_s $shorts (local.get $shorts) (local.get $index)) (i32.const 7))
          (array.get_u $shorts (ref.cast (ref $shorts) (local.get $any)) (local.get $index)))
        (i32.add
          (i32.mul (array.len (local.get $bytes)) (i32.const 5))
          (i32.add
            (i32.mul (ref.test (ref $bytes) (local.get $any)) (i32.const 100000))
            (i32.mul (ref.test (ref $shorts) (local.get $any)) (i32.const 1000000)))))))

  (func (export "missing") (param $kind i32) (param $index i32) (result i32)
    (local $any anyref)
    (local $bytes (ref null $bytes))
    (local $node (ref null $node))
    (if (i32.eq (local.get $kind) (i32.const 0)) (then (return (array.get_u $bytes (local.get $bytes) (local.get $index)))))
    (if (i32.eq (local.get $kind) (i32.const 1)) (then (return (array.len (local.get $bytes)))))
    (if (i32.eq (local.get $kind) (i32.const 2)) (then (return (struct.get $node $value (local.get $node)))))
    (if (i32.eq (local.get $kind) (i32.const 3)) (then (struct.set $node $value (local.get $node) (i32.const 1))))
    (if (i32.eq (local.get $kind) (i32.const 4)) (then (array.set $bytes (local.get $bytes) (i32.const 1) (i32.const 1))))
    (if (i32.eq (local.get $kind) (i32.const 5)) (then (local.set $any (struct.new $node (i32.const 1) (ref.null $node))) (drop (ref.cast (ref $bytes) (local.get $any)))))
    (i32.const 0))

  (func $throw_below (param $depth i32) (param $kind i32) (result i32)
    (local $held i32)
    (local.set $held (i32.mul (local.get $depth) (i32.const 7)))
    (if (i32.eqz (local.get $depth))
      (then
        (if (i32.eq (local.get $kind) (i32.const 1)) (then (throw $other (i64.const 5000000000))))
        (if (i32.eq (local.get $kind) (i32.const 2)) (then (unreachable)))
        (if (i32.eq (local.get $kind) (i32.const 3)) (then (return (call $host (i32.const 3)))))
        (throw $error (i32.const 42) (call $node (i32.const 58) (ref.null $node)))))
    (i32.add (local.get $held) (call $throw_below (i32.sub (local.get $depth) (i32.const 1)) (local.get $kind))))

  ;; Its caller's registers and its own locals have to be as they were at the throw.
  (func $catch (export "catch") (param $depth i32) (param $kind i32) (result i32)
    (local $progress i32)
    (local $node (ref null $node))
    (local.set $progress (i32.const 100000))
    (block $caught_other (result i64)
      (block $caught (result i32 (ref null $node))
        (try_table (catch $error $caught) (catch $other $caught_other)
          (local.set $progress (i32.add (local.get $progress) (i32.const 100000)))
          (drop (call $throw_below (local.get $depth) (local.get $kind)))
          (local.set $progress (i32.const 0)))
        (return (local.get $progress)))
      (local.set $node)
      (i32.add (struct.get $node $value (local.get $node)))
      (i32.add (local.get $progress))
      (return))
    (i32.wrap_i64 (i64.div_u (i64.const 1000000)))
    (i32.add (local.get $progress)))

  (func (export "catch_around") (param $count i32) (param $kind i32) (result i32)
    (local $a i32) (local $b i32) (local $c i32) (local $d i32) (local $e i32)
    (local.set $a (i32.const 1)) (local.set $b (i32.const 2)) (local.set $c (i32.const 3)) (local.set $d (i32.const 4))
    (loop $again
      (local.set $e (i32.add (local.get $e) (call $catch (i32.and (local.get $count) (i32.const 7)) (local.get $kind))))
      (local.set $a (i32.add (local.get $a) (local.get $b)))
      (local.set $b (i32.add (local.get $b) (local.get $c)))
      (local.set $c (i32.add (local.get $c) (local.get $d)))
      (local.set $d (i32.xor (local.get $d) (local.get $a)))
      (br_if $again (local.tee $count (i32.sub (local.get $count) (i32.const 1)))))
    (i32.add (local.get $e) (i32.add (local.get $a) (i32.add (local.get $b) (i32.add (local.get $c) (local.get $d))))))

  ;; The inner block lets it past, and rethrows what the outer one catches.
  (func (export "rethrow") (param $kind i32) (result i32)
    (block $outer (result i32 (ref null $node))
      (try_table (catch $error $outer)
        (block $any (result exnref)
          (try_table (catch_all_ref $any)
            (drop
              (block $inner (result i64)
                (try_table (catch $other $inner)
                  (drop (call $throw_below (i32.const 2) (local.get $kind))))
                (i64.const 0))))
          (return (i32.const -1)))
        (throw_ref))
      (return (i32.const -2)))
    (drop))

  (func $double (param $value i32) (result i32) (i32.mul (local.get $value) (i32.const 2)))

  (func (export "call_reference") (param $which i32) (param $value i32) (result i32)
    (local $function (ref null $unary))
    (if (i32.eq (local.get $which) (i32.const 0)) (then (local.set $function (ref.func $double))))
    (if (i32.eq (local.get $which) (i32.const 1)) (then (local.set $function (ref.func $host))))
    (call_ref $unary (local.get $value) (local.get $function)))

  (func (export "reference_to_host") (result (ref null $unary)) (ref.func $host))

  (func (export "call_given") (param $function (ref null $unary)) (param $value i32) (result i32)
    (i32.add (i32.const 1) (call_ref $unary (local.get $value) (local.get $function))))

  (func $sum (type $wide)
    (i32.add (local.get 0) (i32.add (local.get 1) (i32.add (local.get 2) (i32.add (local.get 3)
      (i32.add (local.get 4) (i32.add (local.get 5) (i32.add (local.get 6) (local.get 7)))))))))

  ;; Two functions with different numbers of parameters take turns, far more often than there is stack for.
  (func $count_down (type $unary)
    (if (i32.eqz (local.get 0)) (then (return (i32.const 7))))
    (return_call $count_down_wide (i32.sub (local.get 0) (i32.const 1)) (i32.const 1) (i32.const 2) (i32.const 3) (i32.const 4) (i32.const 5) (i32.const 6)
      (i32.const 7)))
  (func $count_down_wide (type $wide)
    (if (i32.eqz (local.get 0))
      (then (return_call_ref $wide (local.get 7) (local.get 6) (local.get 5) (local.get 4) (local.get 3) (local.get 2) (local.get 1) (local.get 0) (ref.func $sum))))
    (return_call_ref $unary (i32.sub (local.get 0) (i32.const 1)) (ref.func $count_down)))
  (func (export "tail_calls") (param $count i32) (result i32)
    (i32.add (i32.const 1) (call $count_down (local.get $count))))
  (func (export "tail_call_host") (param $value i32) (result i32) (return_call $host (local.get $value)))
)
