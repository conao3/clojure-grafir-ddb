import Leanassay
import GrafirDdb.Access

open Plausible GrafirDdb.Access

set_option assay.failOnHole true

/-! Strings come from a small alphabet that includes the empty string and whitespace-only strings,
so that duplicate keys, empty attribute names, empty key templates, and blank operands are
frequent. -/

instance (priority := high) : Arbitrary String :=
  ⟨Gen.elements ["a", "b", "ab", "", " ", "\t ", " a"] (by decide)⟩

#assay GrafirDdb.Access.evalTemplate GrafirDdb.Access.joinParts GrafirDdb.Access.KeyPart.text
  GrafirDdb.Access.KeyPart.isMissing GrafirDdb.Access.isBlank GrafirDdb.Access.isBlankCode using
  GrafirDdb.Access.evalTemplate_spec GrafirDdb.Access.evalTemplate_none_of_missing
  GrafirDdb.Access.evalTemplate_prefix_missing GrafirDdb.Access.evalTemplate_prefix_blank
  GrafirDdb.Access.evalTemplate_empty
  GrafirDdb.Access.evalTemplate_nonempty GrafirDdb.Access.evalTemplate_all_present
  GrafirDdb.Access.KeyPart.text_lit GrafirDdb.Access.KeyPart.text_dyn
  GrafirDdb.Access.KeyPart.isMissing_eq GrafirDdb.Access.KeyPart.isMissing_lit
  GrafirDdb.Access.KeyPart.isMissing_none GrafirDdb.Access.KeyPart.isMissing_blank
  GrafirDdb.Access.joinParts_eq GrafirDdb.Access.any_isMissing_eq
  GrafirDdb.Access.isBlankCode_iff GrafirDdb.Access.isBlankCode_boundaries
  GrafirDdb.Access.isBlank_iff GrafirDdb.Access.isBlank_empty

#assay GrafirDdb.Access.validateAccess using
  GrafirDdb.Access.validateAccess_spec GrafirDdb.Access.validateAccess_rejects_scan
  GrafirDdb.Access.validateAccess_requires_pk GrafirDdb.Access.validateAccess_missing_pk
  GrafirDdb.Access.validateAccess_getItem_composite_requires_sk
  GrafirDdb.Access.validateAccess_batchGet_nonempty GrafirDdb.Access.validateAccess_allow_iff

private theorem chunkList_bounds_pos (m fuel : Nat) (l : List String) (hm : 0 < m) :
    ∀ c ∈ chunkList m fuel l, 0 < c.size :=
  fun c hc => (GrafirDdb.Access.chunkList_bounds m fuel l hm c hc).1

private theorem chunkBatchKeys_bounds_pos (keys : Array String) :
    ∀ c ∈ (chunkBatchKeys keys).toList, 0 < c.size :=
  fun c hc => (GrafirDdb.Access.chunkBatchKeys_bounds keys c hc).1

#assay GrafirDdb.Access.dedupKeys using
  GrafirDdb.Access.dedupKeys_push GrafirDdb.Access.dedupKeys_mem
  GrafirDdb.Access.dedupKeys_nodup GrafirDdb.Access.dedupKeys_of_nodup

#assay GrafirDdb.Access.buildProjection using
  GrafirDdb.Access.buildProjection_spec GrafirDdb.Access.buildProjection_mem
  GrafirDdb.Access.buildProjection_no_staticDeny GrafirDdb.Access.buildProjection_omits_denied
  GrafirDdb.Access.buildProjection_preserves_allowed
  GrafirDdb.Access.buildProjection_nonempty_names
  GrafirDdb.Access.buildProjection_filter_staticDeny
  GrafirDdb.Access.buildProjection_insert_staticDeny

set_option assay.maxSize 12 in
#assay GrafirDdb.Access.chunkList GrafirDdb.Access.chunkKeys GrafirDdb.Access.chunkBatchKeys
  GrafirDdb.Access.maxBatchGetKeys using
  GrafirDdb.Access.chunkList_succ_cons GrafirDdb.Access.chunkList_flatten
  chunkList_bounds_pos GrafirDdb.Access.chunkList_full
  GrafirDdb.Access.chunkKeys_bounds GrafirDdb.Access.chunkKeys_flatten GrafirDdb.Access.chunkKeys_full
  GrafirDdb.Access.chunkKeys_nodup GrafirDdb.Access.maxBatchGetKeys_eq
  GrafirDdb.Access.chunkBatchKeys_eq chunkBatchKeys_bounds_pos
  GrafirDdb.Access.chunkBatchKeys_flatten GrafirDdb.Access.chunkBatchKeys_nodup
