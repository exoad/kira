/*
 * Kira JS backend: runtime prelude (mirrors the C facade in c_generator.c).
 *
 * Maps the Kira stdlib surface (kira/core, kira/tuples, kira/collections,
 * kira/result, kira/io, kira/math) onto plain JavaScript. The generated user
 * code sits after this prelude in the same file, so the whole artifact is one
 * self-contained Node script.
 *
 * Type mapping (runtime is untyped; these are the shapes codegen emits):
 *   Int8..Int64 / Float32 / Float64 / Bool -> JS number / boolean
 *   Str                                    -> JS primitive string
 *   Arr<T>                                 -> JS Array
 *   List / Map / Set / Stack / Queue / Deque -> Kira* classes below
 *   Maybe / Result / Exception             -> Kira* classes below
 *   T0..T10 / Pair                         -> KiraT* classes below
 *   User classes                           -> JS classes emitted by codegen
 *   Traits                                 -> erased (duck typing)
 *
 * Memory: GC owns everything. ARC is a C-backend concept and is a no-op here.
 *
 * Print parity: `trace` prints booleans as 1/0 (C %d) and numbers as their
 * decimal representation, so both backends agree on the committed
 * expected.txt for the example ladder.
 */
"use strict";

/* ---- print / trace (C-parity formatting) -------------------------------- */
function kira_format(v) {
  if (typeof v === "boolean") return v ? "1" : "0";
  if (typeof v === "undefined") return "";
  return String(v);
}

function kira_print() {
  let s = "";
  for (let i = 0; i < arguments.length; i++) s += kira_format(arguments[i]);
  process.stdout.write(s);
}

function kira_println() {
  kira_print.apply(null, arguments);
  kira_print("\n");
}

function kira_trace() {
  kira_println.apply(null, arguments);
}

function kira_eprint() {
  let s = "";
  for (let i = 0; i < arguments.length; i++) s += kira_format(arguments[i]);
  process.stderr.write(s);
}

function kira_assert(condition, message) {
  if (!condition) {
    process.stderr.write("kira: assertion failed: " + (message == null ? "" : message) + "\n");
    process.exit(1);
  }
}

/* ---- Str (JS primitive strings) ----------------------------------------- */
function kira_str_length(s) { return s == null ? 0 : s.length; }

function kira_str_isEmpty(s) { return s == null || s.length === 0; }

function kira_str_substring(s, start, end) {
  const n = s == null ? 0 : s.length;
  if (start < 0 || end > n || start > end) throw new Error("kira: Str.substring out of range");
  return s.substring(start, end);
}

function kira_str_charAt(s, index) {
  if (s == null || index < 0 || index >= s.length) throw new Error("kira: Str.charAt out of range");
  return s.charAt(index);
}

function kira_str_contains(s, needle) {
  return s != null && needle != null && s.indexOf(needle) >= 0;
}

function kira_str_startsWith(s, prefix) {
  return s != null && prefix != null && s.startsWith(prefix);
}

function kira_str_endsWith(s, suffix) {
  return s != null && suffix != null && s.endsWith(suffix);
}

/* Split on a delimiter into a Kira List<Str>; mirrors C Str_split. */
function kira_str_split(s, delimiter) {
  const out = kira_list_new();
  if (s == null || delimiter == null || delimiter.length === 0) {
    out.add(s == null ? "" : s);
    return out;
  }
  let cursor = 0;
  for (;;) {
    const hit = s.indexOf(delimiter, cursor);
    if (hit < 0) {
      out.add(s.substring(cursor));
      break;
    }
    out.add(s.substring(cursor, hit));
    cursor = hit + delimiter.length;
  }
  return out;
}

/* Trim only space/tab/newline/CR, exactly like the C backend. */
function kira_str_trim(s) {
  if (s == null) return s;
  const isWs = (c) => c === " " || c === "\t" || c === "\n" || c === "\r";
  let a = 0;
  let b = s.length;
  while (a < b && isWs(s.charAt(a))) a++;
  while (b > a && isWs(s.charAt(b - 1))) b--;
  return s.substring(a, b);
}

/* ASCII-only case mapping, exactly like the C backend. */
function kira_str_toLower(s) {
  if (s == null) return s;
  let out = "";
  for (let i = 0; i < s.length; i++) {
    const c = s.charCodeAt(i);
    out += c >= 65 && c <= 90 ? String.fromCharCode(c + 32) : s.charAt(i);
  }
  return out;
}

function kira_str_toUpper(s) {
  if (s == null) return s;
  let out = "";
  for (let i = 0; i < s.length; i++) {
    const c = s.charCodeAt(i);
    out += c >= 97 && c <= 122 ? String.fromCharCode(c - 32) : s.charAt(i);
  }
  return out;
}

function kira_str_equals(a, b) { return a === b; }

/* djb2, byte-for-byte the same hash as the C backend. */
function kira_str_hashCode(s) {
  if (s == null) return 0;
  let h = 5381;
  for (let i = 0; i < s.length; i++) h = (h * 33 + s.charCodeAt(i)) | 0;
  return h;
}

/* ---- Num (all scalars are JS numbers) ----------------------------------- */
function kira_num_toInt32(v) { return Math.trunc(v); }
function kira_num_toInt64(v) { return Math.trunc(v); }
function kira_num_toFloat32(v) { return Math.fround(v); }
function kira_num_toFloat64(v) { return v; }

/* ---- Maybe / Result / Exception ----------------------------------------- */
class KiraMaybe {
  constructor(present, value) {
    this.present = present;
    this._value = present ? kira_value_copy(value) : undefined;
  }
  get value() { return kira_value_copy(this._value); }
  isSome() { return this.present; }
  isNone() { return !this.present; }
  unwrap() {
    if (!this.present) throw new Error("kira: unwrap() on a None Maybe");
    return kira_value_copy(this._value);
  }
  unwrapOr(fallback) { return kira_value_copy(this.present ? this._value : fallback); }
}

function kira_some(v) { return new KiraMaybe(true, v); }
function kira_none() { return new KiraMaybe(false, undefined); }

/* A value at a value boundary. A struct and a tuple copy themselves recursively,
 * and an Arr, a Maybe or a Result is a value too, so it copies what it holds; a
 * class handle and every scalar stay the same value, which is why a List or a Map
 * is shared. */
function kira_value_copy(v) {
  if (v == null) return v;
  if (typeof v.__kira_copy === "function") return v.__kira_copy();
  if (Array.isArray(v)) return v.map(kira_value_copy);
  if (v instanceof KiraMaybe) return new KiraMaybe(v.present, v._value);
  if (v instanceof KiraResult) return new KiraResult(v.ok, v._value, v._error);
  return v;
}

/* Structural equality: a struct answers its own __kira_eq, and a tuple, a Maybe,
 * a Result, an Arr and a List compare what they hold. A class handle is an identity,
 * so two distinct ones are never equal. */
function kira_value_equals(a, b) {
  if (a === b) return true;
  if (a == null || b == null) return false;
  if (typeof a.__kira_eq === "function") return a.__kira_eq(b);
  if (Array.isArray(a)) {
    if (!Array.isArray(b) || a.length !== b.length) return false;
    for (let i = 0; i < a.length; i++) if (!kira_value_equals(a[i], b[i])) return false;
    return true;
  }
  if (a instanceof KiraMaybe) {
    return b instanceof KiraMaybe && a.present === b.present &&
      (!a.present || kira_value_equals(a._value, b._value));
  }
  if (a instanceof KiraResult) {
    return b instanceof KiraResult && a.ok === b.ok &&
      kira_value_equals(a._value, b._value) && kira_value_equals(a._error, b._error);
  }
  if (a instanceof KiraList) {
    if (!(b instanceof KiraList) || a.values.length !== b.values.length) return false;
    for (let i = 0; i < a.values.length; i++) if (!kira_value_equals(a.values[i], b.values[i])) return false;
    return true;
  }
  return false;
}

class KiraResult {
  constructor(ok, value, error) {
    this.ok = ok;
    this._value = kira_value_copy(value);
    this._error = kira_value_copy(error);
  }
  get value() { return kira_value_copy(this._value); }
  get error() { return kira_value_copy(this._error); }
  isOk() { return this.ok; }
  isErr() { return !this.ok; }
  unwrap() {
    if (!this.ok) throw new Error("kira: unwrap() on an Err Result");
    return kira_value_copy(this._value);
  }
  unwrapErr() {
    if (this.ok) throw new Error("kira: unwrapErr() on an Ok Result");
    return kira_value_copy(this._error);
  }
  __kira_copy() { return new KiraResult(this.ok, this._value, this._error); }
  __kira_eq(other) {
    return other instanceof KiraResult && this.ok === other.ok &&
      kira_value_equals(this._value, other._value) && kira_value_equals(this._error, other._error);
  }
}

function kira_ok(v) { return new KiraResult(true, v, undefined); }
function kira_err(e) { return new KiraResult(false, undefined, e); }

/* ---- Range -------------------------------------------------------------- */
class KiraRange {
  constructor(begin, end, exclusive) {
    this.begin = begin;
    this.end = end;
    this.exclusive = exclusive;
  }
  contains(value) {
    return this.exclusive
      ? value >= this.begin && value < this.end
      : value >= this.begin && value <= this.end;
  }
}

function kira_range_contains(range, value) { return range.contains(value); }

class KiraException {
  constructor(message) {
    this.message = message;
  }
}

/* ---- List --------------------------------------------------------------- */
class KiraList {
  constructor(values) {
    this.values = values == null ? [] : values.map(kira_value_copy);
  }
  size() { return this.values.length; }
  isEmpty() { return this.values.length === 0; }
  add(value) { this.values.push(kira_value_copy(value)); }
  addAll(values) {
    for (let i = 0; i < values.length; i++) this.values.push(kira_value_copy(values[i]));
  }
  get(index) {
    if (index < 0 || index >= this.values.length) throw new Error("kira: List index out of range");
    return kira_value_copy(this.values[index]);
  }
  set(index, value) {
    if (index < 0 || index >= this.values.length) throw new Error("kira: List index out of range");
    this.values[index] = kira_value_copy(value);
  }
  removeAt(index) {
    if (index < 0 || index >= this.values.length) throw new Error("kira: List index out of range");
    return kira_value_copy(this.values.splice(index, 1)[0]);
  }
  clear() { this.values.length = 0; }
  contains(value) { return this.values.some((v) => kira_value_equals(v, value)); }
  toArr() { return this.values.map(kira_value_copy); }
}

function kira_list_new() { return new KiraList(); }

/* ---- Set (linear membership, like the C backend) ------------------------ */
class KiraSet {
  constructor() { this.values = []; }
  size() { return this.values.length; }
  isEmpty() { return this.values.length === 0; }
  add(value) {
    if (this.contains(value)) return false;
    this.values.push(kira_value_copy(value));
    return true;
  }
  remove(value) {
    const i = this.values.findIndex((v) => kira_value_equals(v, value));
    if (i < 0) return false;
    this.values.splice(i, 1);
    return true;
  }
  contains(value) { return this.values.some((v) => kira_value_equals(v, value)); }
  toArr() { return this.values.map(kira_value_copy); }
  clear() { this.values.length = 0; }
}

function kira_set_new() { return new KiraSet(); }

/* ---- Map (native Map; key equality is SameValueZero) -------------------- */
class KiraMap {
  constructor() { this._m = new globalThis.Map(); }
  size() { return this._m.size; }
  isEmpty() { return this._m.size === 0; }
  put(key, value) { this._m.set(key, kira_value_copy(value)); }
  get(key) { return this._m.has(key) ? kira_some(this._m.get(key)) : kira_none(); }
  remove(key) {
    if (!this._m.has(key)) return kira_none();
    const v = this._m.get(key);
    this._m.delete(key);
    return kira_some(v);
  }
  containsKey(key) { return this._m.has(key); }
  containsValue(value) {
    for (const v of this._m.values()) if (kira_value_equals(v, value)) return true;
    return false;
  }
  keys() { return Array.from(this._m.keys()); }
  valuesArr() { return Array.from(this._m.values(), kira_value_copy); }
  entries() {
    const out = [];
    for (const [k, v] of this._m) out.push(new KiraT2(k, kira_value_copy(v)));
    return out;
  }
  clear() { this._m.clear(); }
}

function kira_map_new() { return new KiraMap(); }

/* ---- Stack / Queue / Deque ---------------------------------------------- */
class KiraStack {
  constructor() { this.values = new KiraList(); }
  size() { return this.values.size(); }
  isEmpty() { return this.values.isEmpty(); }
  push(value) { this.values.add(value); }
  pop() {
    return this.size() === 0 ? kira_none() : kira_some(this.values.removeAt(this.size() - 1));
  }
  peek() {
    return this.size() === 0 ? kira_none() : kira_some(this.values.get(this.size() - 1));
  }
  clear() { this.values.clear(); }
}

function kira_stack_new() { return new KiraStack(); }

class KiraQueue {
  constructor() { this.values = new KiraList(); }
  size() { return this.values.size(); }
  isEmpty() { return this.values.isEmpty(); }
  enqueue(value) { this.values.add(value); }
  dequeue() {
    return this.size() === 0 ? kira_none() : kira_some(this.values.removeAt(0));
  }
  peek() {
    return this.size() === 0 ? kira_none() : kira_some(this.values.get(0));
  }
  clear() { this.values.clear(); }
}

function kira_queue_new() { return new KiraQueue(); }

class KiraDeque {
  constructor() { this.values = new KiraList(); }
  size() { return this.values.size(); }
  isEmpty() { return this.values.isEmpty(); }
  pushFront(value) { this.values.values.unshift(kira_value_copy(value)); }
  pushBack(value) { this.values.add(value); }
  popFront() {
    return this.size() === 0 ? kira_none() : kira_some(this.values.removeAt(0));
  }
  popBack() {
    return this.size() === 0 ? kira_none() : kira_some(this.values.removeAt(this.size() - 1));
  }
  clear() { this.values.clear(); }
}

function kira_deque_new() { return new KiraDeque(); }

/* ---- Tuples ------------------------------------------------------------- */
class KiraT0 {
  size() { return 0; }
  __kira_copy() { return new KiraT0(); }
  __kira_eq(other) { return other instanceof KiraT0; }
}

class KiraT1 {
  constructor(first) { this.first = first; }
  size() { return 1; }
  __kira_copy() { return new KiraT1(kira_value_copy(this.first)); }
  __kira_eq(other) { return other instanceof KiraT1 && kira_value_equals(this.first, other.first); }
}

class KiraT2 {
  constructor(first, second) {
    this.first = first;
    this.second = second;
  }
  size() { return 2; }
  __kira_copy() { return new KiraT2(kira_value_copy(this.first), kira_value_copy(this.second)); }
  __kira_eq(other) {
    return other instanceof KiraT2 &&
      kira_value_equals(this.first, other.first) && kira_value_equals(this.second, other.second);
  }
}

class KiraT3 {
  constructor(first, second, third) {
    this.first = first;
    this.second = second;
    this.third = third;
  }
  size() { return 3; }
  __kira_copy() {
    return new KiraT3(
      kira_value_copy(this.first), kira_value_copy(this.second), kira_value_copy(this.third));
  }
  __kira_eq(other) {
    return other instanceof KiraT3 && kira_value_equals(this.first, other.first) &&
      kira_value_equals(this.second, other.second) && kira_value_equals(this.third, other.third);
  }
}

class KiraT4 {
  constructor(first, second, third, fourth) {
    this.first = first;
    this.second = second;
    this.third = third;
    this.fourth = fourth;
  }
  size() { return 4; }
  __kira_copy() {
    return new KiraT4(
      kira_value_copy(this.first), kira_value_copy(this.second),
      kira_value_copy(this.third), kira_value_copy(this.fourth));
  }
  __kira_eq(other) {
    return other instanceof KiraT4 && kira_value_equals(this.first, other.first) &&
      kira_value_equals(this.second, other.second) && kira_value_equals(this.third, other.third) &&
      kira_value_equals(this.fourth, other.fourth);
  }
}

class KiraT5 {
  constructor(first, second, third, fourth, fifth) {
    this.first = first;
    this.second = second;
    this.third = third;
    this.fourth = fourth;
    this.fifth = fifth;
  }
  size() { return 5; }
  __kira_copy() {
    return new KiraT5(
      kira_value_copy(this.first), kira_value_copy(this.second), kira_value_copy(this.third),
      kira_value_copy(this.fourth), kira_value_copy(this.fifth));
  }
  __kira_eq(other) {
    return other instanceof KiraT5 && kira_value_equals(this.first, other.first) &&
      kira_value_equals(this.second, other.second) && kira_value_equals(this.third, other.third) &&
      kira_value_equals(this.fourth, other.fourth) && kira_value_equals(this.fifth, other.fifth);
  }
}

class KiraT6 {
  constructor(first, second, third, fourth, fifth, sixth) {
    this.first = first;
    this.second = second;
    this.third = third;
    this.fourth = fourth;
    this.fifth = fifth;
    this.sixth = sixth;
  }
  size() { return 6; }
  __kira_copy() {
    return new KiraT6(
      kira_value_copy(this.first), kira_value_copy(this.second), kira_value_copy(this.third),
      kira_value_copy(this.fourth), kira_value_copy(this.fifth), kira_value_copy(this.sixth));
  }
  __kira_eq(other) {
    return other instanceof KiraT6 && kira_value_equals(this.first, other.first) &&
      kira_value_equals(this.second, other.second) && kira_value_equals(this.third, other.third) &&
      kira_value_equals(this.fourth, other.fourth) && kira_value_equals(this.fifth, other.fifth) &&
      kira_value_equals(this.sixth, other.sixth);
  }
}

// An empty Arr is this one frozen array: no Arr can grow, and a write to it throws.
const KIRA_EMPTY_ARR = Object.freeze([]);

// __KIRA_JS_PRELUDE_END__
