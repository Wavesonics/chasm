(module
  (import "env" "twice" (func $twice (param i32) (result i32)))
  (memory 1 1)
  (func $fib (export "fib") (param i32) (result i32)
    (if (result i32) (i32.lt_u (local.get 0) (i32.const 2))
      (then (local.get 0))
      (else (i32.add
        (call $fib (i32.sub (local.get 0) (i32.const 1)))
        (call $fib (i32.sub (local.get 0) (i32.const 2)))))))
  (func (export "store_and_load") (param i32 i64) (result i64)
    (i64.store (local.get 0) (local.get 1))
    (i64.load (local.get 0)))
  (func (export "call_twice") (param i32) (result i32)
    (i32.add (call $twice (local.get 0)) (i32.const 1))))
