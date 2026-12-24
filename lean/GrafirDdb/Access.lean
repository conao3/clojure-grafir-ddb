/-!
# DynamoDB access kernel

The safety decisions that every DynamoDB read plan goes through before any network I/O:

- `evalTemplate` evaluates a key template fail-closed: a missing dynamic operand (absent, empty, or
  whitespace only, as decided by `KeyPart.isMissing` and `isBlank`) or an empty result rejects the
  template, so `pk = "U#<sub>"` never degrades into `"U#"`.
- `validateAccess` decides whether an operation may run: `Scan` is always rejected, every operation
  needs a bound partition key, `GetItem` on a composite-key table needs a bound sort key, and
  `BatchGetItem` needs at least one key.
- `buildProjection` lists the projected attribute names: statically denied and empty names are
  dropped, the rest is deduplicated in first-seen order, and statically denied entries never change
  the result (non-interference).
- `chunkKeys` deduplicates keys with `dedupKeys` and partitions them, in order, into chunks of at
  least one and at most `maxChunk` keys; `chunkBatchKeys` uses the `BatchGetItem` limit of 100.

Each function has a specification theorem that determines its output (`evalTemplate_spec`,
`validateAccess_spec`, `dedupKeys_push`, `buildProjection_spec`, `chunkList_full`, ...), next to
the safety theorems stated in terms of the DynamoDB semantics.
-/

namespace GrafirDdb.Access

/-! ## Key templates -/

/-- A part of a key template: a literal, or a dynamic operand that may be missing (`none`). -/
inductive KeyPart
  | lit (s : String)
  | dyn (val : Option String)
  deriving Repr, DecidableEq, Inhabited

/-- Whether the code point is whitespace: the control characters U+0009 to U+000D and U+001C to
U+001F, and the Unicode space, line, and paragraph separators other than the non-breaking spaces
U+00A0, U+2007, and U+202F. -/
def isBlankCode (n : Nat) : Bool :=
  (9 ≤ n && n ≤ 13) || (28 ≤ n && n ≤ 32) || n == 0x1680 || (0x2000 ≤ n && n ≤ 0x2006) ||
    (0x2008 ≤ n && n ≤ 0x200A) || n == 0x2028 || n == 0x2029 || n == 0x205F || n == 0x3000

/-- Whether the string is empty or consists of whitespace only. -/
def isBlank (s : String) : Bool :=
  s.toList.all fun c => isBlankCode c.toNat

/-- Whether the part is a dynamic operand whose value is missing: absent (`none`), empty, or
whitespace only. -/
def KeyPart.isMissing : KeyPart → Bool
  | .lit _ => false
  | .dyn none => true
  | .dyn (some s) => isBlank s

/-- The text that the part contributes to the key. -/
def KeyPart.text : KeyPart → String
  | .lit s => s
  | .dyn (some s) => s
  | .dyn none => ""

/-- The concatenation of the texts of all parts, from left to right. -/
def joinParts (parts : Array KeyPart) : String :=
  parts.foldl (fun acc p => acc ++ p.text) ""

/-- The key that the template evaluates to, or `none` when an operand is missing or the key would
be empty. -/
def evalTemplate (parts : Array KeyPart) : Option String :=
  if parts.any KeyPart.isMissing then
    none
  else
    let s := joinParts parts
    if s = "" then none else some s

/-- The whitespace code points, as explicit ranges. -/
theorem isBlankCode_iff (n : Nat) :
    isBlankCode n = true ↔
      (9 ≤ n ∧ n ≤ 13) ∨ (28 ≤ n ∧ n ≤ 32) ∨ n = 0x1680 ∨ (0x2000 ≤ n ∧ n ≤ 0x2006) ∨
        (0x2008 ≤ n ∧ n ≤ 0x200A) ∨ n = 0x2028 ∨ n = 0x2029 ∨ n = 0x205F ∨ n = 0x3000 := by
  simp [isBlankCode, or_assoc]

/-- Every boundary of the whitespace ranges, including the excluded non-breaking spaces. -/
theorem isBlankCode_boundaries :
    [8, 9, 13, 14, 27, 28, 32, 33, 0xA0, 0x167F, 0x1680, 0x1681, 0x1FFF, 0x2000, 0x2006, 0x2007,
      0x2008, 0x200A, 0x200B, 0x2027, 0x2028, 0x2029, 0x202A, 0x202F, 0x205E, 0x205F, 0x2060,
      0x2FFF, 0x3000, 0x3001].map isBlankCode =
    [false, true, true, false, false, true, true, false, false, false, true, false, false, true,
      true, false, true, true, false, false, true, true, false, false, false, true, false, false,
      true, false] := by
  decide

theorem isBlank_iff (s : String) :
    isBlank s = true ↔ ∀ c ∈ s.toList, isBlankCode c.toNat = true := by
  simp [isBlank]

/-- The empty string is blank. -/
theorem isBlank_empty : isBlank "" = true := by
  decide

theorem KeyPart.text_lit (s : String) : (KeyPart.lit s).text = s := rfl

theorem KeyPart.text_dyn (v : Option String) : (KeyPart.dyn v).text = v.getD "" := by
  cases v <;> rfl

/-- The full specification of a missing part: a dynamic operand that is absent or blank. -/
theorem KeyPart.isMissing_eq (p : KeyPart) :
    p.isMissing = match p with
      | .lit _ => false
      | .dyn v => isBlank (v.getD "") := by
  cases p with
  | lit s => rfl
  | dyn v =>
    cases v with
    | none => exact isBlank_empty.symm
    | some s => rfl

/-- A literal is never missing. -/
theorem KeyPart.isMissing_lit (s : String) : (KeyPart.lit s).isMissing = false := rfl

/-- An absent operand is missing. -/
theorem KeyPart.isMissing_none : (KeyPart.dyn none).isMissing = true := rfl

/-- A blank operand is missing. -/
theorem KeyPart.isMissing_blank (s : String) (h : isBlank s = true) :
    (KeyPart.dyn (some s)).isMissing = true := h

theorem foldl_text (l : List KeyPart) (acc : String) :
    l.foldl (fun acc p => acc ++ p.text) acc = acc ++ String.join (l.map KeyPart.text) := by
  induction l generalizing acc with
  | nil => simp
  | cons p l ih => simp [ih, String.join_cons, String.append_assoc]

theorem joinParts_eq (parts : Array KeyPart) :
    joinParts parts = String.join (parts.toList.map KeyPart.text) := by
  rw [joinParts, ← Array.foldl_toList, foldl_text]
  simp

theorem any_isMissing_iff (parts : Array KeyPart) :
    parts.any KeyPart.isMissing = true ↔ ∃ p ∈ parts.toList, p.isMissing = true := by
  rw [← Array.any_toList, List.any_eq_true]

/-- Whether any part is missing, in terms of absent and blank operands. -/
theorem any_isMissing_eq (parts : Array KeyPart) :
    parts.any KeyPart.isMissing = parts.toList.any fun p => match p with
      | .lit _ => false
      | .dyn v => isBlank (v.getD "") := by
  rw [← Array.any_toList]
  congr 1
  funext p
  exact KeyPart.isMissing_eq p

/-- The full specification: the key is the concatenation of the literals and the operands, unless
an operand is missing or the concatenation is empty. -/
theorem evalTemplate_spec (parts : Array KeyPart) :
    let joined := String.join (parts.toList.map fun p => match p with
      | .lit s => s
      | .dyn v => v.getD "")
    evalTemplate parts =
      if (∀ p ∈ parts.toList, p.isMissing = false) ∧ joined ≠ "" then some joined else none := by
  intro joined
  have hj : joinParts parts = joined := by
    rw [joinParts_eq]
    congr 1
    apply List.map_congr_left
    intro p _
    cases p with
    | lit s => rfl
    | dyn v => exact KeyPart.text_dyn v
  have hm : (∀ p ∈ parts.toList, p.isMissing = false) ↔ ¬ parts.any KeyPart.isMissing = true := by
    rw [any_isMissing_iff]
    constructor
    · intro h ⟨p, hp, hmiss⟩
      rw [h p hp] at hmiss
      exact Bool.false_ne_true hmiss
    · intro h p hp
      cases hmiss : p.isMissing with
      | false => rfl
      | true => exact absurd ⟨p, hp, hmiss⟩ h
  unfold evalTemplate
  dsimp only
  rw [hj]
  by_cases ha : parts.any KeyPart.isMissing = true
  · have : ¬ (∀ p ∈ parts.toList, p.isMissing = false) := fun h => (hm.mp h) ha
    rw [ite_eq_left ha, ite_eq_right (fun h => this h.1)]
  · have : ∀ p ∈ parts.toList, p.isMissing = false := hm.mpr ha
    rw [ite_eq_right ha]
    by_cases he : joined = ""
    · rw [ite_eq_left he, ite_eq_right (fun h => h.2 he)]
    · rw [ite_eq_right he, ite_eq_left ⟨this, he⟩]

/-- A template with a missing operand fails closed. -/
theorem evalTemplate_none_of_missing (parts : Array KeyPart) (p : KeyPart)
    (h : p ∈ parts.toList) (hp : p.isMissing = true) : evalTemplate parts = none := by
  rw [evalTemplate_spec]
  have : ¬ (∀ q ∈ parts.toList, q.isMissing = false) := fun hq => by
    rw [hq p h] at hp
    exact Bool.false_ne_true hp
  exact ite_eq_right (fun hc => this hc.1)

/-- A literal prefix followed by an absent operand never yields the bare prefix. -/
theorem evalTemplate_prefix_missing (pre : String) :
    evalTemplate #[.lit pre, .dyn none] = none :=
  evalTemplate_none_of_missing _ (.dyn none) (by simp) rfl

/-- A literal prefix followed by a blank operand never yields the bare prefix. -/
theorem evalTemplate_prefix_blank (pre s : String) (h : isBlank s = true) :
    evalTemplate #[.lit pre, .dyn (some s)] = none :=
  evalTemplate_none_of_missing _ (.dyn (some s)) (by simp) h

/-- The empty template fails closed. -/
theorem evalTemplate_empty : evalTemplate #[] = none := by
  simp [evalTemplate, joinParts]

/-- An evaluated key is non-empty and comes from a template without missing operands. -/
theorem evalTemplate_nonempty (parts : Array KeyPart) (s : String)
    (h : evalTemplate parts = some s) : s ≠ "" ∧ ∀ p ∈ parts.toList, p.isMissing = false := by
  rw [evalTemplate_spec] at h
  split at h
  · rename_i hc
    simp only [Option.some.injEq] at h
    exact ⟨h ▸ hc.2, hc.1⟩
  · simp at h

/-- A template evaluates exactly when no operand is missing and the key is non-empty. -/
theorem evalTemplate_all_present (parts : Array KeyPart) :
    (evalTemplate parts).isSome = true ↔
      (∀ p ∈ parts.toList, p.isMissing = false) ∧
        String.join (parts.toList.map fun p => match p with
          | .lit s => s
          | .dyn v => v.getD "") ≠ "" := by
  rw [evalTemplate_spec]
  split <;> simp_all

/-! ## Access patterns -/

/-- A DynamoDB read operation. -/
inductive DdbOp
  | getItem
  | query
  | batchGet
  | scan
  deriving Repr, DecidableEq, Inhabited

/-- The access decision for a read operation. -/
inductive AccessDecision
  | allow
  | rejectScan
  | rejectMissingPk
  | rejectMissingSk
  | rejectEmptyBatch
  deriving Repr, DecidableEq, Inhabited

/-- Whether `op` may run on a table with (`hasCompositeKey`) or without a sort key, given whether
the partition key and the sort key are bound and the number of keys of a batch. -/
def validateAccess (op : DdbOp) (hasCompositeKey pkBound skBound : Bool) (batchSize : Nat) :
    AccessDecision :=
  match op with
  | .scan => .rejectScan
  | .getItem =>
    if !pkBound then .rejectMissingPk
    else if hasCompositeKey && !skBound then .rejectMissingSk
    else .allow
  | .query => if !pkBound then .rejectMissingPk else .allow
  | .batchGet =>
    if !pkBound then .rejectMissingPk
    else if batchSize == 0 then .rejectEmptyBatch
    else .allow

/-- The full specification, in order of precedence. -/
theorem validateAccess_spec (op : DdbOp) (c pk sk : Bool) (bs : Nat) :
    validateAccess op c pk sk bs =
      if op = .scan then .rejectScan
      else if pk = false then .rejectMissingPk
      else if op = .getItem ∧ c = true ∧ sk = false then .rejectMissingSk
      else if op = .batchGet ∧ bs = 0 then .rejectEmptyBatch
      else .allow := by
  cases op <;> cases c <;> cases pk <;> cases sk <;> simp [validateAccess]

/-- `Scan` is always rejected. -/
theorem validateAccess_rejects_scan (c pk sk : Bool) (bs : Nat) :
    validateAccess .scan c pk sk bs = .rejectScan := rfl

/-- No operation runs without a bound partition key. -/
theorem validateAccess_requires_pk (op : DdbOp) (c sk : Bool) (bs : Nat) :
    validateAccess op c false sk bs ≠ .allow := by
  cases op <;> simp [validateAccess]

/-- Every operation other than `Scan` without a bound partition key is rejected for that reason. -/
theorem validateAccess_missing_pk (op : DdbOp) (c sk : Bool) (bs : Nat) (h : op ≠ .scan) :
    validateAccess op c false sk bs = .rejectMissingPk := by
  cases op <;> simp_all [validateAccess]

/-- `GetItem` on a composite-key table needs a bound sort key. -/
theorem validateAccess_getItem_composite_requires_sk (pk : Bool) (bs : Nat) :
    validateAccess .getItem true pk false bs ≠ .allow := by
  cases pk <;> simp [validateAccess]

/-- `BatchGetItem` needs at least one key. -/
theorem validateAccess_batchGet_nonempty (c pk sk : Bool) :
    validateAccess .batchGet c pk sk 0 ≠ .allow := by
  cases pk <;> simp [validateAccess]

/-- The exact condition for running an operation. -/
theorem validateAccess_allow_iff (op : DdbOp) (c pk sk : Bool) (bs : Nat) :
    validateAccess op c pk sk bs = .allow ↔
      pk = true ∧
        (op = .query ∨ (op = .getItem ∧ (c = false ∨ sk = true)) ∨ (op = .batchGet ∧ 0 < bs)) := by
  cases op <;> cases c <;> cases pk <;> cases sk <;> simp [validateAccess] <;> omega

/-! ## Deduplication -/

/-- The keys without repetitions, each at the position of its first occurrence. -/
def dedupKeys (keys : Array String) : Array String :=
  keys.foldl (fun acc k => if acc.contains k then acc else acc.push k) #[]

/-- Induction over an array by appending its elements one by one. -/
theorem pushInduction {α : Type} {motive : Array α → Prop} (empty : motive #[])
    (push : ∀ xs x, motive xs → motive (xs.push x)) (xs : Array α) : motive xs := by
  rcases xs with ⟨l⟩
  rw [← List.reverse_reverse l]
  generalize l.reverse = r
  induction r with
  | nil => exact empty
  | cons x r ih =>
    rw [List.reverse_cons]
    have : (⟨r.reverse ++ [x]⟩ : Array α) = (⟨r.reverse⟩ : Array α).push x := by
      apply Array.toList_inj.mp
      simp
    rw [this]
    exact push _ x ih

theorem dedupKeys_empty : dedupKeys #[] = #[] := rfl

/-- `dedupKeys` adds a key at the end exactly when it hasn't seen it before. -/
theorem dedupKeys_push (keys : Array String) (k : String) :
    dedupKeys (keys.push k) =
      if k ∈ (dedupKeys keys).toList then dedupKeys keys else (dedupKeys keys).push k := by
  rw [dedupKeys, Array.foldl_push, ← dedupKeys]
  by_cases h : k ∈ (dedupKeys keys).toList
  · have hc : (dedupKeys keys).contains k = true := by simpa using h
    rw [ite_eq_left hc, ite_eq_left h]
  · have hc : ¬ (dedupKeys keys).contains k = true := by simpa using h
    rw [ite_eq_right hc, ite_eq_right h]

theorem dedupKeys_mem (keys : Array String) (k : String) :
    k ∈ (dedupKeys keys).toList ↔ k ∈ keys.toList := by
  induction keys using pushInduction with
  | empty => simp [dedupKeys_empty]
  | push keys x ih =>
    rw [dedupKeys_push]
    split
    · rename_i h
      simp only [Array.toList_push, List.mem_append, List.mem_singleton]
      constructor
      · intro hk; exact Or.inl (ih.mp hk)
      · rintro (hk | rfl)
        · exact ih.mpr hk
        · exact h
    · simp [ih]

theorem dedupKeys_nodup (keys : Array String) : (dedupKeys keys).toList.Nodup := by
  induction keys using pushInduction with
  | empty => simp [dedupKeys_empty]
  | push keys x ih =>
    rw [dedupKeys_push]
    split
    · exact ih
    · rename_i h
      simp only [Array.toList_push]
      rw [List.nodup_append]
      refine ⟨ih, by simp, ?_⟩
      intro a ha b hb
      simp only [List.mem_singleton] at hb
      subst hb
      intro hab
      exact h (hab ▸ ha)

/-- A list without repetitions is left unchanged, so the order of first occurrences is kept. -/
theorem dedupKeys_of_nodup (keys : Array String) (h : keys.toList.Nodup) : dedupKeys keys = keys := by
  induction keys using pushInduction with
  | empty => rfl
  | push keys x ih =>
    simp only [Array.toList_push] at h
    rw [List.nodup_append] at h
    obtain ⟨h1, -, h3⟩ := h
    rw [dedupKeys_push, ih h1]
    have : x ∉ keys.toList := fun hx => h3 x hx x (List.mem_singleton_self x) rfl
    simp [this]

/-! ## Projections -/

/-- How an attribute enters the projection: requested and allowed, statically denied (masked), or
needed as a helper (authorization `:requires` attributes and parent keys). -/
inductive AttrKind
  | allowed
  | staticDeny
  | helper
  deriving Repr, DecidableEq, Inhabited

/-- A candidate attribute of the projection. -/
structure AttrReq where
  name : String
  kind : AttrKind
  deriving Repr, DecidableEq, Inhabited

/-- The projected attribute names: non-empty names that aren't statically denied, without
repetitions, in first-seen order. -/
def buildProjection (reqs : Array AttrReq) : Array String :=
  dedupKeys ((reqs.filter fun r => r.name != "" && r.kind != .staticDeny).map (·.name))

/-- The full specification. -/
theorem buildProjection_spec (reqs : Array AttrReq) :
    buildProjection reqs =
      dedupKeys ((reqs.toList.filter fun r => r.name != "" && r.kind != .staticDeny).map
        (·.name)).toArray := by
  simp only [buildProjection]
  congr 1
  apply Array.toList_inj.mp
  simp

theorem buildProjection_mem (reqs : Array AttrReq) (nm : String) :
    nm ∈ (buildProjection reqs).toList ↔
      ∃ r ∈ reqs.toList, r.name = nm ∧ nm ≠ "" ∧ r.kind ≠ .staticDeny := by
  rw [buildProjection_spec, dedupKeys_mem]
  simp only [List.mem_map, List.mem_filter, Bool.and_eq_true, bne_iff_ne, ne_eq]
  constructor
  · rintro ⟨r, ⟨hr, hn, hk⟩, rfl⟩
    exact ⟨r, hr, rfl, hn, hk⟩
  · rintro ⟨r, hr, rfl, hn, hk⟩
    exact ⟨r, ⟨hr, hn, hk⟩, rfl⟩

/-- A projected name comes from an entry with that non-empty name that isn't statically denied. -/
theorem buildProjection_no_staticDeny (reqs : Array AttrReq) (nm : String)
    (h : nm ∈ (buildProjection reqs).toList) :
    ∃ r ∈ reqs.toList, r.name = nm ∧ nm ≠ "" ∧ r.kind ≠ .staticDeny :=
  (buildProjection_mem reqs nm).mp h

/-- A name whose every entry is statically denied is never projected. -/
theorem buildProjection_omits_denied (reqs : Array AttrReq) (nm : String)
    (h : ∀ r ∈ reqs.toList, r.name = nm → r.kind = .staticDeny) :
    nm ∉ (buildProjection reqs).toList := by
  intro hm
  obtain ⟨r, hr, hn, -, hk⟩ := buildProjection_no_staticDeny reqs nm hm
  exact hk (h r hr hn)

/-- Every non-empty allowed or helper name is projected. -/
theorem buildProjection_preserves_allowed (reqs : Array AttrReq) (r : AttrReq)
    (hr : r ∈ reqs.toList) (hn : r.name ≠ "") (hk : r.kind ≠ .staticDeny) :
    r.name ∈ (buildProjection reqs).toList :=
  (buildProjection_mem reqs r.name).mpr ⟨r, hr, rfl, hn, hk⟩

theorem buildProjection_nodup (reqs : Array AttrReq) : (buildProjection reqs).toList.Nodup := by
  unfold buildProjection
  exact dedupKeys_nodup _

theorem buildProjection_nonempty_names (reqs : Array AttrReq) :
    ∀ nm ∈ (buildProjection reqs).toList, nm ≠ "" := by
  intro nm hm
  obtain ⟨_, _, _, hn, _⟩ := buildProjection_no_staticDeny reqs nm hm
  exact hn

/-- Non-interference: dropping every statically denied entry doesn't change the projection. -/
theorem buildProjection_filter_staticDeny (reqs : Array AttrReq) :
    buildProjection (reqs.filter fun r => r.kind != .staticDeny) = buildProjection reqs := by
  rw [buildProjection_spec, buildProjection_spec, Array.toList_filter, List.filter_filter]
  congr 3
  apply List.filter_congr
  intro r _
  cases r.kind <;> simp

/-- Non-interference: inserting a statically denied entry anywhere doesn't change the projection. -/
theorem buildProjection_insert_staticDeny (a b : Array AttrReq) (n : String) :
    buildProjection (a ++ #[⟨n, .staticDeny⟩] ++ b) = buildProjection (a ++ b) := by
  rw [buildProjection_spec, buildProjection_spec]
  simp

/-! ## `BatchGetItem` chunking -/

/-- The largest number of keys of one `BatchGetItem` request. -/
def maxBatchGetKeys : Nat := 100

/-- The keys `l` cut into consecutive chunks of `m` keys, the last one possibly shorter, with
`fuel` chunks at most. -/
def chunkList (m : Nat) : Nat → List String → List (Array String)
  | 0, _ => []
  | fuel + 1, l => if l.isEmpty then [] else (l.take m).toArray :: chunkList m fuel (l.drop m)

/-- The deduplicated keys cut into consecutive chunks of at least one and at most `maxChunk` keys
(`maxChunk = 0` counts as 1). -/
def chunkKeys (maxChunk : Nat) (keys : Array String) : Array (Array String) :=
  let ks := (dedupKeys keys).toList
  (chunkList (max maxChunk 1) ks.length ks).toArray

/-- The deduplicated keys cut into `BatchGetItem` requests of at most 100 keys. -/
def chunkBatchKeys (keys : Array String) : Array (Array String) :=
  chunkKeys maxBatchGetKeys keys

theorem maxBatchGetKeys_eq : maxBatchGetKeys = 100 := rfl

theorem chunkList_succ_cons (m fuel : Nat) (k : String) (ks : List String) :
    chunkList m (fuel + 1) (k :: ks) =
      ((k :: ks).take m).toArray :: chunkList m fuel ((k :: ks).drop m) := by
  simp [chunkList]

theorem chunkList_flatten (m fuel : Nat) (l : List String) (_hm : 0 < m) (hf : l.length ≤ fuel) :
    ((chunkList m fuel l).map Array.toList).flatten = l := by
  induction fuel generalizing l with
  | zero =>
    have : l = [] := List.eq_nil_of_length_eq_zero (by omega)
    subst this; rfl
  | succ fuel ih =>
    cases l with
    | nil => rfl
    | cons k ks =>
      rw [chunkList_succ_cons, List.map_cons, List.flatten_cons]
      rw [ih]
      · simp
      · simp only [List.length_drop, List.length_cons] at hf ⊢
        omega

theorem chunkList_bounds (m fuel : Nat) (l : List String) (hm : 0 < m) :
    ∀ c ∈ chunkList m fuel l, 0 < c.size ∧ c.size ≤ m := by
  induction fuel generalizing l with
  | zero => simp [chunkList]
  | succ fuel ih =>
    cases l with
    | nil => simp [chunkList]
    | cons k ks =>
      intro c hc
      rw [chunkList_succ_cons, List.mem_cons] at hc
      rcases hc with rfl | hc
      · simp only [List.size_toArray, List.length_take, List.length_cons]
        omega
      · exact ih _ c hc

/-- Every chunk but the last one is full, so the chunking is unique. -/
theorem chunkList_full (m fuel : Nat) (l : List String) :
    ∀ c ∈ (chunkList m fuel l).dropLast, c.size = m := by
  induction fuel generalizing l with
  | zero => simp [chunkList]
  | succ fuel ih =>
    cases l with
    | nil => simp [chunkList]
    | cons k ks =>
      intro c hc
      rw [chunkList_succ_cons] at hc
      cases hrest : chunkList m fuel ((k :: ks).drop m) with
      | nil => simp [hrest] at hc
      | cons d ds =>
        rw [hrest, List.dropLast_cons_cons, List.mem_cons] at hc
        rcases hc with rfl | hc
        · have hne : (k :: ks).drop m ≠ [] := by
            intro h0
            rw [h0] at hrest
            cases fuel <;> simp [chunkList] at hrest
          have hlen : m < (k :: ks).length := by
            rw [Ne, List.drop_eq_nil_iff] at hne
            omega
          simp only [List.size_toArray, List.length_take]
          omega
        · exact ih _ c (hrest ▸ hc)

theorem chunkKeys_bounds (maxChunk : Nat) (keys : Array String) :
    ∀ c ∈ (chunkKeys maxChunk keys).toList, 0 < c.size ∧ c.size ≤ max maxChunk 1 := by
  intro c hc
  exact chunkList_bounds _ _ _ (by omega) c hc

theorem chunkKeys_flatten (maxChunk : Nat) (keys : Array String) :
    ((chunkKeys maxChunk keys).toList.map Array.toList).flatten = (dedupKeys keys).toList :=
  chunkList_flatten _ _ _ (by omega) (Nat.le_refl _)

theorem chunkKeys_full (maxChunk : Nat) (keys : Array String) :
    ∀ c ∈ (chunkKeys maxChunk keys).toList.dropLast, c.size = max maxChunk 1 :=
  chunkList_full _ _ _

theorem chunkKeys_nodup (maxChunk : Nat) (keys : Array String) :
    ((chunkKeys maxChunk keys).toList.map Array.toList).flatten.Nodup := by
  rw [chunkKeys_flatten]
  exact dedupKeys_nodup keys

theorem chunkBatchKeys_eq (keys : Array String) :
    chunkBatchKeys keys = chunkKeys 100 keys := rfl

/-- Every `BatchGetItem` chunk holds between 1 and 100 keys. -/
theorem chunkBatchKeys_bounds (keys : Array String) :
    ∀ c ∈ (chunkBatchKeys keys).toList, 0 < c.size ∧ c.size ≤ 100 :=
  chunkKeys_bounds maxBatchGetKeys keys

/-- The chunks hold exactly the deduplicated keys, in order: no key is lost or added. -/
theorem chunkBatchKeys_flatten (keys : Array String) :
    ((chunkBatchKeys keys).toList.map Array.toList).flatten = (dedupKeys keys).toList :=
  chunkKeys_flatten maxBatchGetKeys keys

theorem chunkBatchKeys_full (keys : Array String) :
    ∀ c ∈ (chunkBatchKeys keys).toList.dropLast, c.size = 100 :=
  chunkKeys_full maxBatchGetKeys keys

theorem chunkBatchKeys_empty : chunkBatchKeys #[] = #[] := rfl

/-- No key is requested twice. -/
theorem chunkBatchKeys_nodup (keys : Array String) :
    ((chunkBatchKeys keys).toList.map Array.toList).flatten.Nodup :=
  chunkKeys_nodup maxBatchGetKeys keys

end GrafirDdb.Access
