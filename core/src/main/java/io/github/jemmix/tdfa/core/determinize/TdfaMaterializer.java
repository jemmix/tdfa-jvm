package io.github.jemmix.tdfa.core.determinize;

import io.github.jemmix.tdfa.core.budget.Budgets;
import io.github.jemmix.tdfa.core.budget.PatternTooLargeException;
import io.github.jemmix.tdfa.core.budget.WorkMeter;
import io.github.jemmix.tdfa.core.dfa.DfaStateBuilder;
import io.github.jemmix.tdfa.core.dfa.Range;
import io.github.jemmix.tdfa.core.dfa.Tdfa;
import io.github.jemmix.tdfa.core.regopt.Cfg;
import io.github.jemmix.tdfa.core.regopt.Cfg.Block;
import io.github.jemmix.tdfa.core.regopt.Cfg.Op;
import io.github.jemmix.tdfa.core.regopt.Optimize;
import io.github.jemmix.tdfa.core.report.CompileObserver;
import io.github.jemmix.tdfa.core.tnfa.Tnfa;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.Objects;

import static io.github.jemmix.tdfa.core.dfa.Tdfa.OP_APPEND_POS;
import static io.github.jemmix.tdfa.core.dfa.Tdfa.OP_COPY;
import static io.github.jemmix.tdfa.core.dfa.Tdfa.OP_END;
import static io.github.jemmix.tdfa.core.dfa.Tdfa.OP_SET_NIL;
import static io.github.jemmix.tdfa.core.dfa.Tdfa.OP_SET_POS;
import static io.github.jemmix.tdfa.core.dfa.Tdfa.rangeCount;

/**
 * Post-determinization pipeline: register optimization (BT22 §6.3),
 * flat-array materialization, minimization via register-aware Moore's
 * algorithm (paper §6.2.2), and final artifact assembly. Consumes the
 * {@link DeterminizedDfa} value; the builders and the determinization
 * data behind them leave scope as the pipeline advances, so the memory
 * peak of the flat-array phase is not stacked on top of the
 * determinization scratch.
 */
final class TdfaMaterializer {
    private final Tnfa nfa;
    private final boolean longest;
    private final WorkMeter meter;
    private final CompileObserver obs;
    private final boolean debug = Boolean.getBoolean("tdfa.debug");
    /**
     * Cap on materialized CFG successor arcs: buildCfg materializes TRANSITIVE zero-op
     * reachability as direct edges (liveness needs them), and φ-variant
     * finals can make that product explode — the pathological shape was a
     * 287-state DFA whose CFG had 22,637 blocks and 157,176,487 edges
     * (≈6,940 successors/block): liveness then burned ~60 s at library
     * budget. Sane shapes are orders of magnitude below the cap.
     */
    private final long maxCfgEdges = Budgets.maxCfgEdges();

    private TdfaMaterializer(Tnfa nfa, boolean longest, WorkMeter meter, CompileObserver obs) {
        this.nfa = nfa;
        this.longest = longest;
        this.meter = meter;
        this.obs = obs;
    }

    /**
     * Run the post-determinization stages over {@code det} and assemble the
     * final {@link Tdfa}. {@code meter} must be the same ledger the
     * determinization ticked, so one CPU budget covers the whole compile.
     */
    static Tdfa finish(DeterminizedDfa det, Tnfa nfa, boolean longest, WorkMeter meter, CompileObserver observer) {
        return new TdfaMaterializer(nfa, longest, meter, Objects.requireNonNull(observer, "observer")).run(det);
    }

    private Tdfa run(DeterminizedDfa det) {
        int finalRegBase = regopt(det);
        FlatDfa flat = flatten(det, finalRegBase); // last reader of the builders/accept sets
        minimize(flat);
        ensureRangesSorted(flat);
        int[] hiPrefix = buildHiPrefix(flat);
        return assemble(flat, hiPrefix);
    }

    // ========================= register optimization (BT22 §6.3) =========================

    /**
     * Whole-DFA register optimization: build the op-level CFG over all
     * (state, range) transition blocks and accepting states' final blocks,
     * run the liveness/rename/DCE passes, and write the optimized op
     * sequences back into the builders. Skipped (reporting so) when
     * disabled by knob or out of the state bound — the unoptimized
     * register layout is always a correct fallback.
     *
     * @return the final-register block base after optimization (the
     *         default layout keeps working registers [0..T-1] and final
     *         registers [T..2T-1]).
     */
    private int regopt(DeterminizedDfa det) {
        // Compile knobs, read once per compilation (policy: Tdfa javadoc).
        final boolean regoptEnabled = !Boolean.getBoolean("tdfa.noregopt");
        final int regoptMaxStates = Integer.getInteger("tdfa.regopt.max", 2000);
        int finalRegBase = nfa.tagCount;
        long tReg = System.nanoTime();
        int n = det.stateCount;
        // Multi-valued compiles skip §6.3 by design: liveness/rename over
        // append ops needs the paper's V[i] = V[j]·h value propagation and
        // append-vs-everything interference (BT22 §3.3), which the
        // single-valued passes here do not model. The unoptimized register
        // layout is exact; the opt-in lane trades registers for correctness.
        if (regoptEnabled && !nfa.multiValuedTags && nfa.tagCount > 0 && n > 1 && n <= regoptMaxStates) {
            Cfg cfg = buildCfg(det.builders, det.accept, nfa.tagCount, det.registerCount);
            Optimize.optimize(cfg, meter);
            cfgWriteBack(cfg, det.builders);
            finalRegBase = cfg.finalRegBase;
            if (debug) {
                System.err.println("[tdfa] regopt: regs " + cfg.initialRegCount + " -> " + cfg.regCount
                    + " (finalRegBase=" + finalRegBase + ")"
                    + (cfg.dceRemovedOps > 0 ? " DCE removed " + cfg.dceRemovedOps + " ops" : ""));
            }
            obs.stage(CompileObserver.Stage.REGOPT, System.nanoTime() - tReg, cfg.regCount);
            obs.note("regopt", "regs " + cfg.initialRegCount + "->" + cfg.regCount);
        } else {
            obs.stage(CompileObserver.Stage.REGOPT, System.nanoTime() - tReg, 2 * nfa.tagCount);
            obs.note("regopt",
                !regoptEnabled ? "disabled" : nfa.multiValuedTags ? "skipped (multi-valued)" : "skipped (bounds)");
        }
        return finalRegBase;
    }

    /**
     * Build a {@link Cfg} from the post-determinization builder list. Each
     * {@code (state, range-with-ops)} pair becomes a BASIC block; each
     * accepting state with non-empty ops becomes a FINAL block
     * (position-aware states get one FINAL block per φ variant). Arcs skip
     * zero-op transitions: a BASIC block's successors are all blocks
     * reachable from its target state through TRANSITIVE zero-op paths —
     * that transitive closure is what register liveness needs.
     */
    private Cfg buildCfg(List<DfaStateBuilder> builders, BitSet accept, int tagCount, int initialRegCount) {
        Cfg cfg = new Cfg(tagCount, initialRegCount);
        int n = builders.size();
        // First pass: create blocks.
        int[][] rangeBlockIds = new int[n][];
        @SuppressWarnings("unchecked")
        List<Integer>[] basicLeaving = new List[n];
        int[] finalBlockAt = new int[n];
        @SuppressWarnings("unchecked")
        List<Integer>[] finalVariantBlocks = new List[n];
        for (int s = 0; s < n; s++) {
            finalVariantBlocks[s] = new ArrayList<>();
        }
        Arrays.fill(finalBlockAt, -1);
        for (int s = 0; s < n; s++) {
            basicLeaving[s] = new ArrayList<>();
        }
        for (int s = 0; s < n; s++) {
            meter.tick();
            DfaStateBuilder sb = builders.get(s);
            rangeBlockIds[s] = new int[sb.ranges.size()];
            Arrays.fill(rangeBlockIds[s], -1);
            for (int r = 0; r < sb.ranges.size(); r++) {
                meter.tick(); // per (state, range): pass 1 is real work, budget-visible
                Range range = sb.ranges.get(r);
                if (range.ops == null || range.ops.length == 0) {
                    continue;
                }
                Block blk = cfg.newBlock(Cfg.BLOCK_BASIC, s, r);
                decodeOps(range.ops, blk.ops);
                rangeBlockIds[s][r] = cfg.blocks.size() - 1;
                basicLeaving[s].add(rangeBlockIds[s][r]);
            }
            // Partial-whole side blocks: the whole walk's op blocks. They
            // join the same liveness universe — successor arcs are the
            // UNION of both relations' zero-op reachability (a superset of
            // either walk's real successors, i.e. conservative for
            // liveness: no register read on any walk is ever missed).
            if (sb.wholeRanges != null) {
                for (int r = 0; r < sb.wholeRanges.size(); r++) {
                    meter.tick();
                    Range range = sb.wholeRanges.get(r);
                    if (range.ops == null || range.ops.length == 0) {
                        continue;
                    }
                    if (range.target < 0) {
                        continue;
                    } // DEAD markers carry no ops and no successors
                    Block blk = cfg.newBlock(Cfg.BLOCK_BASIC, s, r);
                    blk.whole = true;
                    decodeOps(range.ops, blk.ops);
                    basicLeaving[s].add(cfg.blocks.size() - 1);
                }
            }
            if (accept.get(s)) {
                if (sb.finalOpsVariants != null) {
                    // Position-aware state: one FINAL block per φ variant
                    // (rangeIndex = variant index). No default block — the
                    // runtime selects per posFlags and never uses
                    // stateFinalOpsOff for this state.
                    for (int v = 0; v < sb.finalOpsVariants.length; v++) {
                        Block vb = cfg.newBlock(Cfg.BLOCK_FINAL, s, v);
                        if (sb.finalOpsVariants[v] != null) {
                            decodeOps(sb.finalOpsVariants[v], vb.ops);
                        }
                        finalVariantBlocks[s].add(cfg.blocks.size() - 1);
                    }
                } else {
                    Block fb = cfg.newBlock(Cfg.BLOCK_FINAL, s, -1);
                    if (sb.finalOpsArr != null) {
                        decodeOps(sb.finalOpsArr, fb.ops);
                    }
                    finalBlockAt[s] = cfg.blocks.size() - 1;
                }
            }
        }
        // Second pass: successor arcs. BASIC block at state s with range.target s' ->
        // all blocks (BASIC + FINAL) reachable from s' through zero-op transitions.
        long cfgEdges = 0;
        for (Block blk : cfg.blocks) {
            if (blk.kind != Cfg.BLOCK_BASIC) {
                continue;
            }
            DfaStateBuilder blkOwner = builders.get(blk.stateId);
            int target = blk.whole ? blkOwner.wholeRanges.get(blk.rangeIndex).target
                : blkOwner.ranges.get(blk.rangeIndex).target;
            if (target < 0) {
                continue;
            } // DEAD marker: no successors
            BitSet visited = new BitSet();
            ArrayDeque<Integer> frontier = new ArrayDeque<>();
            frontier.push(target);
            visited.set(target);
            while (!frontier.isEmpty()) {
                meter.tick(); // per BFS node per block: the successor-arc pass
                int t = frontier.pop();
                int arcs = basicLeaving[t].size() + finalVariantBlocks[t].size();
                if (finalBlockAt[t] != -1) {
                    arcs++;
                }
                blk.successors.addAll(basicLeaving[t]);
                if (finalBlockAt[t] != -1) {
                    blk.successors.add(finalBlockAt[t]);
                }
                blk.successors.addAll(finalVariantBlocks[t]);
                // Per ARC, not per node: materializing the dense lists is
                // the work (see maxCfgEdges).
                meter.tick(arcs);
                cfgEdges += arcs;
                if (cfgEdges > maxCfgEdges) {
                    throw new PatternTooLargeException("pattern too large: TDFA CFG edge budget exceeded (" + cfgEdges
                        + " successor arcs at block " + cfg.blocks.size() + "; cap " + maxCfgEdges + " — raise -D"
                        + Budgets.COMPILE_MEMORY_PROP + " if you need denser graphs)");
                }
                DfaStateBuilder tb = builders.get(t);
                addZeroOpFrontier(tb.ranges, visited, frontier);
                if (tb.wholeRanges != null) {
                    addZeroOpFrontier(tb.wholeRanges, visited, frontier);
                }
            }
        }
        return cfg;
    }

    /**
     * Push targets of zero-op transitions of one relation onto the
     * successor frontier (shared by the pruned and whole lists — the
     * union is the conservative liveness reachability).
     */
    private void addZeroOpFrontier(List<Range> list, BitSet visited, ArrayDeque<Integer> frontier) {
        for (int r = 0; r < list.size(); r++) {
            meter.tick(); // per range: the scan itself is the work on bomb shapes
            Range tr = list.get(r);
            if (tr.ops != null && tr.ops.length > 0) {
                continue;
            } // op-bearing: not skipped
            if (tr.target < 0) {
                continue;
            }
            if (!visited.get(tr.target)) {
                visited.set(tr.target);
                frontier.push(tr.target);
            }
        }
    }

    /**
     * Decode a flat ops triple-stream into CFG op objects.
     */
    private void decodeOps(int[] flat, List<Op> out) {
        for (int i = 0; i < flat.length; i += 3) {
            meter.tick(); // per op: decode allocates the op objects
            int op = flat[i], dst = flat[i + 1], src = flat[i + 2];
            if (op == OP_END) {
                break;
            }
            switch (op) {
                case OP_SET_POS :
                    out.add(Cfg.Op.setPos(dst));
                    break;
                case OP_SET_NIL :
                    out.add(Cfg.Op.setNil(dst));
                    break;
                case OP_COPY :
                    out.add(Cfg.Op.copy(dst, src));
                    break;
                default :
                    throw new IllegalStateException("bad op: " + op);
            }
        }
    }

    /**
     * Encode CFG op objects back into the flat (opcode, dst, src) triple
     * stream; empty op lists encode to null (the "no ops" form).
     */
    private static int[] encodeOps(List<Op> ops) {
        if (ops.isEmpty()) {
            return null;
        }
        int[] flat = new int[ops.size() * 3];
        for (int i = 0; i < ops.size(); i++) {
            Op op = ops.get(i);
            switch (op.kind) {
                case Cfg.KIND_SET :
                    flat[i * 3] = op.value == Cfg.VAL_POS ? OP_SET_POS : OP_SET_NIL;
                    flat[i * 3 + 1] = op.dst;
                    flat[i * 3 + 2] = 0;
                    break;
                case Cfg.KIND_COPY :
                    flat[i * 3] = OP_COPY;
                    flat[i * 3 + 1] = op.dst;
                    flat[i * 3 + 2] = op.src;
                    break;
                default :
                    throw new IllegalStateException("cannot encode op kind " + op.kind);
            }
        }
        return flat;
    }

    /**
     * Flush optimized CFG ops back into the builders' Range/finalOpsArr slots.
     */
    private void cfgWriteBack(Cfg cfg, List<DfaStateBuilder> builders) {
        for (Block blk : cfg.blocks) {
            int[] encoded = encodeOps(blk.ops);
            DfaStateBuilder sb = builders.get(blk.stateId);
            if (blk.kind == Cfg.BLOCK_BASIC) {
                if (blk.whole) {
                    sb.wholeRanges.get(blk.rangeIndex).ops = encoded;
                } else {
                    sb.ranges.get(blk.rangeIndex).ops = encoded;
                }
            } else if (blk.kind == Cfg.BLOCK_FINAL) {
                if (blk.rangeIndex >= 0) {
                    sb.finalOpsVariants[blk.rangeIndex] = encoded;
                } else {
                    sb.finalOpsArr = encoded;
                }
            }
        }
    }

    // ========================= flat-array materialization =========================

    /**
     * Freeze the builders into the flat int[] tables the artifact (and the
     * minimizer) consume: two passes — coalesce/sort/count, then allocate
     * and populate. After this the boxed builders have no reader left.
     *
     * <p>No gap filling: dead (target=-1) entries between live ranges are
     * semantically unnecessary — every consumer treats "no entry matches"
     * as death — and for wide Unicode classes they would double the entry
     * count (~700 live + ~700 gap fillers for \w under (?u)), halving scan
     * speed. sortByMaskSpecificity keeps ranges sorted by lo (mask bits
     * only break ties), so downstream sorted-order assumptions hold.
     */
    private FlatDfa flatten(DeterminizedDfa det, int finalRegBase) {
        int n = det.stateCount;
        // First pass: coalesce + mask-specificity sort on every state's
        // ranges, compute totals.
        int totalRanges = 0;
        int totalWholeRanges = 0;
        int totalOpsSlots = 1; // reserve ops[0] = OP_END for the "no ops" case (opsOff=0 means empty)
        for (int s = 0; s < n; s++) {
            meter.tick();
            DfaStateBuilder sb = det.builders.get(s);
            sb.coalesce();
            sb.sortByMaskSpecificity();
            totalRanges += sb.ranges.size();
            for (Range r : sb.ranges) {
                meter.tick();
                if (r.ops != null && r.ops.length > 0) {
                    totalOpsSlots += r.ops.length + 1;
                } // +1 for OP_END
            }
            if (sb.wholeRanges != null) {
                totalWholeRanges += sb.wholeRanges.size();
                for (Range r : sb.wholeRanges) {
                    meter.tick();
                    if (r.ops != null && r.ops.length > 0) {
                        totalOpsSlots += r.ops.length + 1;
                    } // +1 for OP_END
                }
            }
            if (det.accept.get(s)) {
                int[] f = sb.finalOpsArr;
                if (f != null && f.length > 0) {
                    totalOpsSlots += f.length + 1;
                }
                if (sb.finalOpsVariants != null) {
                    for (int[] v : sb.finalOpsVariants) {
                        if (v != null && v.length > 0) {
                            totalOpsSlots += v.length + 1;
                        }
                    }
                }
            }
        }

        // Second pass: allocate flat arrays and populate.
        FlatDfa flat = new FlatDfa(n, totalRanges, totalWholeRanges, totalOpsSlots, det, nfa.tagCount, finalRegBase,
            det.cutRejectInternal != null && !det.cutRejectInternal.isEmpty());
        flat.gateRows = det.gateRows;
        flat.gateRowOff = det.gateRowOff;
        flat.gateRowCount = det.gateRowCount;
        flat.gateDone = det.gateDone;
        int opsHead = 1; // next free slot in ops (slot 0 reserved)
        int rangesHead = 0; // next free slot in ranges (in units of 5 ints)
        int wholeHead = 0; // next free slot in wholeRanges (in units of 5 ints)
        boolean[] finalVariantState = new boolean[n];
        for (int s = 0; s < n; s++) {
            meter.tick();
            DfaStateBuilder sb = det.builders.get(s);
            int k = sb.ranges.size();
            int rangeBase = rangesHead;
            for (int i = 0; i < k; i++) {
                meter.tick();
                Range r = sb.ranges.get(i);
                int o = rangesHead * 5;
                flat.ranges[o] = r.lo;
                flat.ranges[o + 1] = r.hi;
                flat.ranges[o + 2] = r.target;
                int opsOff;
                if (r.ops == null || r.ops.length == 0) {
                    opsOff = 0; // shared "empty" sentinel at ops[0]
                } else {
                    opsOff = opsHead;
                    for (int j = 0; j < r.ops.length; j += 3) {
                        flat.ops[opsHead] = r.ops[j];
                        flat.ops[opsHead + 1] = r.ops[j + 1];
                        flat.ops[opsHead + 2] = r.ops[j + 2];
                        flat.globalMaxReg = Math.max(flat.globalMaxReg, r.ops[j + 1] + 1);
                        if (r.ops[j] == OP_COPY || r.ops[j] == OP_APPEND_POS) {
                            flat.globalMaxReg = Math.max(flat.globalMaxReg, r.ops[j + 2] + 1);
                        }
                        opsHead += 3;
                    }
                    flat.ops[opsHead++] = OP_END;
                }
                flat.ranges[o + 3] = opsOff;
                flat.ranges[o + 4] = r.requiredMask;
                if (flat.rangeSil != null && r.flags != 0) {
                    flat.rangeSil[rangesHead] = r.flags;
                }
                rangesHead++;
            }
            if (sb.wholeRanges != null && !sb.wholeRanges.isEmpty()) {
                if (sb.wholeRanges.size() > 0xFFFF) {
                    throw new PatternTooLargeException("tdfa: state " + s + " needs " + sb.wholeRanges.size()
                        + " whole-side entries — exceeds the 16-bit wholeCount packing (pattern too large)");
                }
                flat.wholeBase[s] = wholeHead;
                flat.wholeCount[s] = sb.wholeRanges.size();
                for (int i = 0; i < sb.wholeRanges.size(); i++) {
                    meter.tick();
                    Range r = sb.wholeRanges.get(i);
                    int o = wholeHead * 5;
                    flat.wholeRanges[o] = r.lo;
                    flat.wholeRanges[o + 1] = r.hi;
                    flat.wholeRanges[o + 2] = r.target;
                    int wholeOpsOff;
                    if (r.ops == null || r.ops.length == 0) {
                        wholeOpsOff = 0;
                    } else {
                        wholeOpsOff = opsHead;
                        for (int j = 0; j < r.ops.length; j += 3) {
                            flat.ops[opsHead] = r.ops[j];
                            flat.ops[opsHead + 1] = r.ops[j + 1];
                            flat.ops[opsHead + 2] = r.ops[j + 2];
                            flat.globalMaxReg = Math.max(flat.globalMaxReg, r.ops[j + 1] + 1);
                            if (r.ops[j] == OP_COPY || r.ops[j] == OP_APPEND_POS) {
                                flat.globalMaxReg = Math.max(flat.globalMaxReg, r.ops[j + 2] + 1);
                            }
                            opsHead += 3;
                        }
                        flat.ops[opsHead++] = OP_END;
                    }
                    flat.wholeRanges[o + 3] = wholeOpsOff;
                    flat.wholeRanges[o + 4] = r.requiredMask;
                    if (flat.wholeRangeSil != null && r.flags != 0) {
                        flat.wholeRangeSil[wholeHead] = r.flags;
                    }
                    wholeHead++;
                }
            }
            int finalOpsOff = 0;
            if (sb.finalOpsArr != null && sb.finalOpsArr.length > 0) {
                finalOpsOff = opsHead;
                int[] f = sb.finalOpsArr;
                for (int j = 0; j < f.length; j += 3) {
                    flat.ops[opsHead] = f[j];
                    flat.ops[opsHead + 1] = f[j + 1];
                    flat.ops[opsHead + 2] = f[j + 2];
                    flat.globalMaxReg = Math.max(flat.globalMaxReg, f[j + 1] + 1);
                    if (f[j] == OP_COPY || f[j] == OP_APPEND_POS) {
                        flat.globalMaxReg = Math.max(flat.globalMaxReg, f[j + 2] + 1);
                    }
                    opsHead += 3;
                }
                flat.ops[opsHead++] = OP_END;
            }
            boolean isAccept = det.accept.get(s);
            flat.base[s] = rangeBase;
            if (k > 0xFFFF) {
                // The 16-bit rangeCount pack in stateMeta would silently
                // wrap (validate cannot detect it post-pack — the count
                // reads back wrong-but-plausible). Fail the compile loudly.
                throw new PatternTooLargeException("tdfa: state " + s + " needs " + k
                    + " range entries — exceeds the 16-bit rangeCount packing (pattern too large)");
            }
            // Meta: bit 0 accept, bits 1-16 rangeCount, bit 17 E7's
            // cut-reject-accept (the \X cluster's exit accepts — the
            // runner's region walk rejects them at a cut when the cluster
            // continues into the cut code point), bit 18 E9's
            // cut-reject-internal (the \X cluster's CONSUMED states — the
            // flag probes silence their end reads unless the region end
            // cuts a pair at to-1), bit 19 E7's cut-reject-consumed, and
            // bits 20-31 the possessive-exit completion gate (bit 20 =
            // the state's accepts are gated; bits 21-31 = the lookahead's
            // seed node — the runner consults it at the accept and
            // suppresses the recording when the raced iteration completes
            // over the actual input). Riding meta keeps the minimizer's
            // remap correct for free (the attribute signature keys the
            // bits).
            int gateBits = 0;
            if (det.gateSeeds != null && det.gateSeeds[s] >= 0) {
                gateBits = (1 << 20) | ((det.gateSeeds[s] & 0x7FF) << 21);
            }
            flat.meta[s] = ((k & 0xFFFF) << 1) | (isAccept ? 1 : 0)
                | (det.cutRejectAccept != null && det.cutRejectAccept.get(s) ? (1 << 17) : 0)
                | (det.cutRejectInternal != null && det.cutRejectInternal.get(s) ? (1 << 18) : 0)
                | (det.cutRejectConsumed != null && det.cutRejectConsumed.get(s) ? (1 << 19) : 0) | gateBits;
            flat.finalOpsOff[s] = finalOpsOff;
            if (sb.finalOpsVariants != null && isAccept) {
                finalVariantState[s] = true;
                if (flat.finalOpsByMask == null) {
                    flat.finalOpsByMask = new int[n * flat.posFlagCells];
                }
                int[] variantOff = new int[sb.finalOpsVariants.length];
                for (int v = 0; v < variantOff.length; v++) {
                    int[] f = sb.finalOpsVariants[v];
                    variantOff[v] = 0; // empty ops: accept fires, no ops
                    if (f != null && f.length > 0) {
                        variantOff[v] = opsHead;
                        for (int j = 0; j < f.length; j += 3) {
                            flat.ops[opsHead] = f[j];
                            flat.ops[opsHead + 1] = f[j + 1];
                            flat.ops[opsHead + 2] = f[j + 2];
                            flat.globalMaxReg = Math.max(flat.globalMaxReg, f[j + 1] + 1);
                            if (f[j] == OP_COPY || f[j] == OP_APPEND_POS) {
                                flat.globalMaxReg = Math.max(flat.globalMaxReg, f[j + 2] + 1);
                            }
                            opsHead += 3;
                        }
                        flat.ops[opsHead++] = OP_END;
                    }
                }
                for (int M = 0; M < flat.posFlagCells; M++) {
                    int v = sb.finalMaskVariant[M];
                    flat.finalOpsByMask[s * flat.posFlagCells + M] = v < 0 ? -1 : variantOff[v];
                }
                if (sb.finalGateVariant != null) {
                    if (flat.finalGateByMask == null) {
                        flat.finalGateByMask = new int[n * flat.posFlagCells];
                    }
                    System.arraycopy(sb.finalGateVariant, 0, flat.finalGateByMask, s * flat.posFlagCells,
                        flat.posFlagCells);
                }
                if (flat.finalOpsOff[s] == 0 && variantOff.length > 0) {
                    flat.finalOpsOff[s] = variantOff[0];
                } // sane default for non-runtime consumers
            }
        }
        if (flat.finalOpsByMask != null) {
            // The table is authoritative for every state when present:
            // uniform accepting states point all cells at their φ;
            // non-accepting states stay all -1 (never read).
            for (int s = 0; s < n; s++) {
                if (!finalVariantState[s]) {
                    int off = (flat.meta[s] & 1) != 0 ? flat.finalOpsOff[s] : -1;
                    Arrays.fill(flat.finalOpsByMask, s * flat.posFlagCells, s * flat.posFlagCells + flat.posFlagCells,
                        off);
                }
            }
        }
        if (flat.finalGateByMask != null) {
            // The same fill for the gate rows: the mask-uniform states get
            // the state-level formula's exact answer per cell (acceptGate's
            // old path, preserved verbatim — the formula never answers -1;
            // the uniform φ cells are all live, so neither do these);
            // non-accepting states stay -1.
            for (int s = 0; s < n; s++) {
                if (finalVariantState[s]) {
                    continue;
                }
                if ((flat.meta[s] & 1) == 0) {
                    Arrays.fill(flat.finalGateByMask, s * flat.posFlagCells, s * flat.posFlagCells + flat.posFlagCells,
                        -1);
                    continue;
                }
                int a = flat.acceptMask[s];
                Arrays.fill(flat.finalGateByMask, s * flat.posFlagCells, s * flat.posFlagCells + flat.posFlagCells, 0);
                if (a != 0) {
                    for (int M = 0; M < flat.posFlagCells; M++) {
                        if ((M & a) == a) {
                            flat.finalGateByMask[s * flat.posFlagCells + M] = a;
                        }
                    }
                }
            }
        }
        return flat;
    }

    // ========================= minimization (paper §6.2.2) =========================

    /**
     * Minimize via register-aware Moore's algorithm: transitions on the
     * same symbol but with different register ops count as different
     * transitions (op sequences interned to unique ids for O(1)
     * comparison — the paper's "unique numeric identifiers"). Comparison
     * may have false negatives (non-identical but semantically equivalent
     * op lists), which only yields a suboptimal — not incorrect —
     * minimization; running after register optimization gives the best
     * input. On success the partition is renumbered so the start state's
     * class becomes state 0 and the flat arrays are rebuilt over class
     * representatives.
     *
     * <p>Skipped above the {@code tdfa.minimize.max} bound (default
     * 20000) — Moore is O(n²) worst-case and subset construction with
     * map-dedup already tends to produce minimal DFAs (dictionary
     * alternations save ~30s of pure overhead by skipping). The fixpoint
     * is metered; because the unminimized DFA is still correct, budget
     * exhaustion here DEGRADES (skip the pass) rather than failing the
     * compile.
     */
    private void minimize(FlatDfa flat) {
        long tMin = System.nanoTime();
        // Toggle post-determinization minimization: default on
        // (-Dtdfa.nominimize disables). Knob policy: Tdfa javadoc.
        final boolean minimizeEnabled = !Boolean.getBoolean("tdfa.nominimize");
        final int minimizeMaxStates = Integer.getInteger("tdfa.minimize.max", 20000);
        int n = flat.stateCount;
        if (minimizeEnabled && n > 1 && n <= minimizeMaxStates) {
            int[] partition;
            try {
                DfaMinimizer m = new DfaMinimizer(n, flat.meta, flat.base, flat.finalOpsOff, flat.ranges, flat.ops,
                    flat.entryMask, flat.acceptMask, flat.stopOnAcceptMask, flat.finalOpsByMask, flat.finalGateByMask,
                    flat.wholeBase, flat.wholeCount, flat.wholeRanges, flat.rangeSil, flat.wholeRangeSil, longest,
                    flat.posFlagCells, meter);
                partition = m.computePartition();
            } catch (PatternTooLargeException overBudget) {
                obs.note("minimize", "skipped (compute budget)");
                if (debug) {
                    System.err.println("[tdfa] minimize degraded: " + overBudget.getMessage());
                }
                partition = null;
            }
            if (partition != null) {
                applyPartition(flat, partition);
            }
        }
        obs.stage(CompileObserver.Stage.MINIMIZE, System.nanoTime() - tMin, flat.stateCount);
    }

    /**
     * Rewrite {@code flat} in place over the Moore partition: each class
     * keeps its representative (first state) arrays, range targets are
     * remapped through the partition, and shared tables (entry/accept
     * masks, stop table, per-M final ops) are copied per class. Ops
     * blocks are untouched — offsets, not contents, identify them.
     */
    private void applyPartition(FlatDfa flat, int[] partition) {
        int n = flat.stateCount;
        int newN = 0;
        for (int p : partition) {
            newN = Math.max(newN, p + 1);
        }
        if (newN >= n) {
            return;
        }
        // Renumber so the start state's partition becomes state 0 (preserves invariant).
        int[] renum = new int[newN];
        Arrays.fill(renum, -1);
        int nextId = 0;
        for (int s = 0; s < n; s++) {
            int p = partition[s];
            if (renum[p] == -1) {
                renum[p] = nextId++;
            }
        }
        newN = nextId;
        int[] rep = new int[newN];
        Arrays.fill(rep, -1);
        for (int s = 0; s < n; s++) {
            int g = renum[partition[s]];
            partition[s] = g;
            if (rep[g] == -1) {
                rep[g] = s;
            }
        }
        int newTotalRanges = 0;
        int newTotalWholeRanges = 0;
        for (int g = 0; g < newN; g++) {
            newTotalRanges += rangeCount(flat.meta[rep[g]]);
            if (flat.wholeBase != null && flat.wholeBase[rep[g]] >= 0) {
                newTotalWholeRanges += flat.wholeCount[rep[g]];
            }
        }
        int[] minMeta = new int[newN];
        int[] minBase = new int[newN];
        int[] minFinalOpsOff = new int[newN];
        int[] minEntryMask = new int[newN];
        int[] minAcceptMask = new int[newN];
        int cells = flat.posFlagCells;
        int[] minStopMask = flat.stopOnAcceptMask != null ? new int[newN * cells] : null;
        int[] minRanges = new int[newTotalRanges * 5];
        int[] minFinalOpsByMask = flat.finalOpsByMask != null ? new int[newN * cells] : null;
        int[] minFinalGateByMask = flat.finalGateByMask != null ? new int[newN * cells] : null;
        int[] minWholeBase = flat.wholeRanges != null ? new int[newN] : null;
        int[] minWholeCount = flat.wholeRanges != null ? new int[newN] : null;
        int[] minWholeRanges = newTotalWholeRanges > 0 ? new int[newTotalWholeRanges * 5] : null;
        // E9: the per-entry silencing flags remap alongside their tables.
        byte[] minRangeSil = flat.rangeSil != null ? new byte[newTotalRanges] : null;
        byte[] minWholeRangeSil =
            flat.wholeRangeSil != null && newTotalWholeRanges > 0 ? new byte[newTotalWholeRanges] : null;
        if (minWholeBase != null) {
            Arrays.fill(minWholeBase, -1);
        }
        int minRangesHead = 0;
        int minWholeHead = 0;
        for (int g = 0; g < newN; g++) {
            int r = rep[g];
            minMeta[g] = flat.meta[r];
            minBase[g] = minRangesHead;
            minFinalOpsOff[g] = flat.finalOpsOff[r];
            minEntryMask[g] = flat.entryMask[r];
            minAcceptMask[g] = flat.acceptMask[r];
            if (minStopMask != null) {
                System.arraycopy(flat.stopOnAcceptMask, r * cells, minStopMask, g * cells, cells);
            }
            if (minFinalOpsByMask != null) {
                System.arraycopy(flat.finalOpsByMask, r * cells, minFinalOpsByMask, g * cells, cells);
            }
            if (minFinalGateByMask != null) {
                System.arraycopy(flat.finalGateByMask, r * cells, minFinalGateByMask, g * cells, cells);
            }
            int base = flat.base[r];
            int count = rangeCount(flat.meta[r]);
            for (int i = 0; i < count; i++) {
                int o = (base + i) * 5;
                int no = minRangesHead * 5;
                minRanges[no] = flat.ranges[o];
                minRanges[no + 1] = flat.ranges[o + 1];
                int t = flat.ranges[o + 2];
                minRanges[no + 2] = (t == -1) ? -1 : partition[t];
                minRanges[no + 3] = flat.ranges[o + 3];
                minRanges[no + 4] = flat.ranges[o + 4];
                if (minRangeSil != null && flat.rangeSil != null && flat.rangeSil[base + i] != 0) {
                    minRangeSil[minRangesHead] = 1;
                }
                minRangesHead++;
            }
            if (minWholeRanges != null && flat.wholeBase != null && flat.wholeBase[r] >= 0) {
                minWholeBase[g] = minWholeHead;
                minWholeCount[g] = flat.wholeCount[r];
                int wbase = flat.wholeBase[r];
                for (int i = 0; i < flat.wholeCount[r]; i++) {
                    int o = (wbase + i) * 5;
                    int no = minWholeHead * 5;
                    minWholeRanges[no] = flat.wholeRanges[o];
                    minWholeRanges[no + 1] = flat.wholeRanges[o + 1];
                    int t = flat.wholeRanges[o + 2];
                    minWholeRanges[no + 2] = (t == -1) ? -1 : partition[t];
                    minWholeRanges[no + 3] = flat.wholeRanges[o + 3];
                    minWholeRanges[no + 4] = flat.wholeRanges[o + 4];
                    if (minWholeRangeSil != null && flat.wholeRangeSil != null && flat.wholeRangeSil[wbase + i] != 0) {
                        minWholeRangeSil[minWholeHead] = 1;
                    }
                    minWholeHead++;
                }
            }
        }
        if (debug) {
            System.err.println("[tdfa] minimized: " + n + " -> " + newN + " states");
        }
        flat.stateCount = newN;
        flat.meta = minMeta;
        flat.base = minBase;
        flat.finalOpsOff = minFinalOpsOff;
        flat.entryMask = minEntryMask;
        flat.acceptMask = minAcceptMask;
        flat.stopOnAcceptMask = minStopMask;
        flat.ranges = minRanges;
        flat.rangeSil = minRangeSil != null ? minRangeSil : flat.rangeSil;
        flat.finalOpsByMask = minFinalOpsByMask;
        flat.finalGateByMask = minFinalGateByMask != null ? minFinalGateByMask : flat.finalGateByMask;
        flat.wholeBase = minWholeBase != null ? minWholeBase : flat.wholeBase;
        flat.wholeCount = minWholeCount != null ? minWholeCount : flat.wholeCount;
        flat.wholeRanges = minWholeRanges != null ? minWholeRanges : flat.wholeRanges;
        flat.wholeRangeSil = minWholeRangeSil != null ? minWholeRangeSil : flat.wholeRangeSil;
    }

    // ========================= artifact assembly =========================

    /**
     * Ensure per-state range entries are sorted by lo (stable: equal-lo
     * groups keep their mask-specificity order). The builders emit
     * sorted, but the minimizer / regopt rewrite can reorder within a
     * state; the runtime's binary search over lo requires the order.
     * The whole side table gets the same treatment.
     */
    private void ensureRangesSorted(FlatDfa flat) {
        for (int s = 0; s < flat.stateCount; s++) {
            int cnt = (flat.meta[s] >>> 1) & 0xFFFF, b = flat.base[s];
            sortStateIfNeeded(flat.ranges, b, cnt);
            if (flat.wholeRanges != null && flat.wholeBase[s] >= 0) {
                sortStateIfNeeded(flat.wholeRanges, flat.wholeBase[s], flat.wholeCount[s]);
            }
        }
    }

    private void sortStateIfNeeded(int[] rg, int b, int cnt) {
        boolean sorted = true;
        for (int i = 1; i < cnt; i++) {
            if (rg[(b + i) * 5] < rg[(b + i - 1) * 5]) {
                sorted = false;
                break;
            }
        }
        if (sorted) {
            return;
        }
        // Pack (lo << 32) | original index for a stable sort by lo, then
        // permute the 5-int entry groups in place.
        long[] keys = new long[cnt];
        for (int i = 0; i < cnt; i++) {
            keys[i] = ((long) rg[(b + i) * 5] << 32) | i;
        }
        Arrays.sort(keys);
        int[] tmp = new int[cnt * 5];
        for (int i = 0; i < cnt; i++) {
            int src = (int) (keys[i] & 0xFFFFFFFFL) * 5;
            System.arraycopy(rg, (b + src) * 5, tmp, i * 5, 5);
        }
        System.arraycopy(tmp, 0, rg, b * 5, cnt * 5);
    }

    /**
     * Rebuild the per-entry hi-prefix (max hi of all earlier entries in
     * the state) over the final, possibly remapped arrays — the runner's
     * quick-reject scan over wide ranges. One table per relation.
     */
    private int[] buildHiPrefix(FlatDfa flat) {
        int[] hiPrefix = new int[flat.ranges.length / 5];
        for (int s = 0; s < flat.stateCount; s++) {
            int cnt = (flat.meta[s] >>> 1) & 0xFFFF, b = flat.base[s], maxHi = Integer.MIN_VALUE;
            for (int i = 0; i < cnt; i++) {
                int hi = flat.ranges[(b + i) * 5 + 1];
                if (hi > maxHi) {
                    maxHi = hi;
                }
                hiPrefix[b + i] = maxHi;
            }
        }
        if (flat.wholeRanges != null && flat.wholeRanges.length > 0) {
            int[] wholeHi = new int[flat.wholeRanges.length / 5];
            for (int s = 0; s < flat.stateCount; s++) {
                if (flat.wholeBase[s] < 0) {
                    continue;
                }
                int cnt = flat.wholeCount[s], b = flat.wholeBase[s], maxHi = Integer.MIN_VALUE;
                for (int i = 0; i < cnt; i++) {
                    int hi = flat.wholeRanges[(b + i) * 5 + 1];
                    if (hi > maxHi) {
                        maxHi = hi;
                    }
                    wholeHi[b + i] = maxHi;
                }
            }
            flat.wholeHiPrefix = wholeHi;
        }
        return hiPrefix;
    }

    /**
     * Assemble the {@link Tdfa}: pick the stop-table storage tier (full
     * int[n*64] table vs 1 B/state uniform tier vs none in POSIX), report
     * the materialization facts (the "tables" note: state/range/byte
     * counts for memory attribution), and construct the frozen artifact.
     */
    private Tdfa assemble(FlatDfa flat, int[] hiPrefix) {
        int stateCount = flat.stateCount;
        // Uniformity facts for the stop-table tier: per-state (all
        // posFlags cells identical within each state) and global (... and
        // identical across states).
        boolean perStateUniform = true;
        boolean globalUniform = true;
        int acceptCnt = 0;
        for (int s = 0; s < stateCount; s++) {
            if ((flat.meta[s] & 1) != 0) {
                acceptCnt++;
            }
        }
        // POSIX has no stop table at all; report the same "uniform"
        // attribution it always had (the all-NEVER_STOP fill it would
        // trivially satisfy) without the O(n*cells) scan.
        if (flat.stopOnAcceptMask != null) {
            int cells = flat.posFlagCells;
            int globalVal = flat.stopOnAcceptMask.length > 0 ? flat.stopOnAcceptMask[0] : 0;
            for (int s = 0; s < stateCount && perStateUniform; s++) {
                int v0 = flat.stopOnAcceptMask[s * cells];
                for (int m = 1; m < cells; m++) {
                    if (flat.stopOnAcceptMask[s * cells + m] != v0) {
                        perStateUniform = false;
                        globalUniform = false;
                        break;
                    }
                }
                if (v0 != globalVal) {
                    globalUniform = false;
                }
            }
        }
        // Storage tier: POSIX -> neither (readers gate on Perl mode);
        // Perl + per-state-uniform -> byte[n]; general Perl -> int[n*cells].
        byte[] uniformStop = null;
        int[] finalStop = null;
        if (!longest) {
            if (perStateUniform) {
                uniformStop = new byte[stateCount];
                for (int s = 0; s < stateCount; s++) {
                    uniformStop[s] = flat.stopOnAcceptMask[s * flat.posFlagCells] != 0 ? (byte) 1 : 0;
                }
            } else {
                finalStop = flat.stopOnAcceptMask;
            }
        }
        obs.note("tables",
            "states=" + stateCount + " ranges=" + (flat.ranges.length / 5) + " accept=" + acceptCnt + " bytes{ranges="
                + (flat.ranges.length * 4L) + ",stopMask="
                + (uniformStop != null ? uniformStop.length : finalStop != null ? finalStop.length * 4L : 0)
                + ",entryMask=" + (flat.entryMask.length * 4L) + ",acceptMask=" + (flat.acceptMask.length * 4L)
                + ",ops=" + (flat.ops.length * 4L) + ",hiPrefix=" + (hiPrefix.length * 4L) + ",scalars="
                + ((flat.meta.length + flat.base.length + flat.finalOpsOff.length) * 4L + stateCount) + "}"
                + " stopMaskUniform=" + (perStateUniform ? (globalUniform ? "global" : "perState") : "no")
                + (flat.gateRows != null
                    ? " exitGate{nodes=" + flat.gateRowOff.length + ",rows=" + (flat.gateRows.length / 3) + "}" : "")
                + (flat.wholeRanges != null ? " wholeSide{entries=" + (flat.wholeRanges.length / 5) + ",bytes="
                    + ((flat.wholeRanges.length + flat.wholeBase.length + flat.wholeCount.length
                        + (flat.wholeHiPrefix != null ? flat.wholeHiPrefix.length : 0)) * 4L)
                    + ",complete=" + flat.wholeSideComplete + "}" : ""));
        boolean fixed = hasFixed(nfa.fixedBase);
        GateOrder.Result gateOrder = GateOrder.of(nfa);
        return new Tdfa(nfa.tagCount, nfa.groupCount, nfa.namedGroups, flat.globalMaxReg, flat.finalRegBase, 0,
            stateCount, flat.meta, flat.base, flat.finalOpsOff, flat.finalOpsByMask, flat.finalGateByMask, flat.ranges,
            flat.ops, hiPrefix, flat.entryMask, flat.acceptMask, longest, finalStop, uniformStop, nfa.multiline,
            nfa.unicodeWordBoundary, nfa.wordRanges, nfa.graphemeTables, fixed ? nfa.fixedBase : null,
            fixed ? nfa.fixedOffset : null, flat.pikeCutMatters, flat.wholeRanges, flat.wholeBase, flat.wholeCount,
            flat.wholeHiPrefix, flat.wholeSideComplete, nfa.multiValuedTags, nfa.semantics, flat.posFlagCells,
            nfa.hasSupplementaryStarts, nfa.rootBeginAnchor, gateOrder == null ? null : gateOrder.order,
            gateOrder == null ? 0 : gateOrder.cyclic, flat.rangeSil, flat.wholeRangeSil, flat.gateRows, flat.gateRowOff,
            flat.gateRowCount, flat.gateDone);
    }

    /**
     * True iff the fixed-tag annotation table names any fixed tag.
     */
    private static boolean hasFixed(int[] fixedBase) {
        if (fixedBase == null) {
            return false;
        }
        for (int i = 1; i < fixedBase.length; i++) {
            if (fixedBase[i] != 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * Flat-array form of the DFA: the builders' range/ops lists frozen
     * into int[] tables. Minimization may replace the per-state arrays
     * with renumbered copies (fields are mutable for that rewrite); the
     * shared ops stream is never rewritten — remapping only touches range
     * targets and per-state offsets.
     */
    private static final class FlatDfa {
        int stateCount;
        /**
         * [state] → packed (rangeCount << 1) | acceptBit.
         */
        int[] meta;
        /**
         * [state] → range base index into ranges.
         */
        int[] base;
        /**
         * [state] → final-ops offset into ops (0 = the shared empty block).
         */
        int[] finalOpsOff;
        /**
         * 5 ints per entry: lo, hi, target, opsOff, requiredMask.
         */
        int[] ranges;
        /**
         * E9: per-entry silencing flags, parallel to {@link #ranges} (one
         * byte per 5-int entry): bit 0 set = the atom's own transition
         * (every stepping config mid-cluster for a {@code \X}) — the flag
         * probes skip it (java's capped scan). Null when no {@code \X}.
         */
        byte[] rangeSil;
        /**
         * The possessive-exit completion gate's node tables, copied
         * verbatim from the determinized value (they are state-INDEPENDENT
         * — the minimizer never touches them; the per-state seeds ride
         * meta, which it does remap). Null when the compile built no
         * gates.
         */
        int[] gateRows;
        int[] gateRowOff;
        int[] gateRowCount;
        byte[] gateDone;
        /**
         * Partial-whole side table (null when the compile never fired the
         * pike cut on any state or the side was abandoned): 5 ints per
         * entry like {@link #ranges}, holding the UNCUT whole-walk
         * relation of the states in {@link #wholeBase} (cut contexts'
         * uncut targets; uncut contexts mirror {@link #ranges}).
         */
        int[] wholeRanges;
        /**
         * E9: per-entry silencing flags, parallel to {@link #wholeRanges}.
         * Null when no {@code \X} or no side table.
         */
        byte[] wholeRangeSil;
        /**
         * [state] → base index into wholeRanges, or -1 (the whole walk
         * then dispatches on {@link #ranges}, which is the exact uncut
         * relation of that state).
         */
        int[] wholeBase;
        /**
         * [state] → entry count in wholeRanges (0 when base < 0).
         */
        int[] wholeCount;
        /**
         * True iff the side table completed (never abandoned); see
         * {@link DeterminizedDfa#wholeSideComplete}.
         */
        boolean wholeSideComplete;
        /**
         * Per-entry hi-prefix of {@link #wholeRanges} (assigned by
         * {@link #buildHiPrefix}); null when no side table.
         */
        int[] wholeHiPrefix;
        /**
         * Op stream, 3 ints per op + OP_END terminator; ops[0] = OP_END is
         * the shared "no ops" sentinel.
         */
        final int[] ops;
        int[] entryMask;
        int[] acceptMask;
        /**
         * [state * posFlagCells + posFlags] stop decisions; null in POSIX.
         */
        int[] stopOnAcceptMask;
        /**
         * [state * posFlagCells + posFlags] → final-ops offset or -1; null
         * unless some state has position-aware φ variants.
         */
        int[] finalOpsByMask;
        /**
         * [state * posFlagCells + posFlags] → the accept winner's gate
         * mask (E3/E9: acceptGate's per-cell answer — -1 no accept, 0
         * ungated, else the required gates). Allocated iff
         * {@link #finalOpsByMask} is: a state whose accept configs MIX a
         * gated and an ungated variant has no state-level mask, and the
         * intersection (0) read as "ungated" loses the gated winner's
         * held-gate end flags. Uniform states keep exact state-level
         * answers (their one winner's mask IS the intersection).
         */
        int[] finalGateByMask;
        /**
         * Cells per state in the posFlags-indexed tables (see
         * {@link DeterminizedDfa#posFlagCells}); frozen from the
         * determinized value, read by the flat-table build, the
         * minimizer rewrite and the artifact assembly.
         */
        final int posFlagCells;
        final boolean pikeCutMatters;
        int globalMaxReg;
        int finalRegBase;

        FlatDfa(int stateCount, int totalRanges, int totalWholeRanges, int totalOpsSlots, DeterminizedDfa det,
            int tagCount, int finalRegBase, boolean anyCutReject) {
            this.stateCount = stateCount;
            this.meta = new int[stateCount];
            this.base = new int[stateCount];
            this.finalOpsOff = new int[stateCount];
            this.ranges = new int[totalRanges * 5];
            this.wholeRanges = totalWholeRanges > 0 ? new int[totalWholeRanges * 5] : null;
            // E9: per-entry silencing flags, parallel to ranges/wholeRanges —
            // allocated only when the pattern has a \X (null otherwise; the
            // flag is then trivially false everywhere).
            this.rangeSil = anyCutReject ? new byte[totalRanges] : null;
            this.wholeRangeSil = anyCutReject && totalWholeRanges > 0 ? new byte[totalWholeRanges] : null;
            this.wholeBase = new int[stateCount];
            this.wholeCount = new int[stateCount];
            Arrays.fill(this.wholeBase, -1);
            this.wholeSideComplete = det.wholeSideComplete;
            this.ops = new int[totalOpsSlots];
            this.ops[0] = OP_END; // opsOff=0 means "empty block"
            this.entryMask = det.entryMask;
            this.acceptMask = det.acceptMask;
            this.stopOnAcceptMask = det.stopOnAcceptMask;
            this.posFlagCells = det.posFlagCells;
            this.pikeCutMatters = det.pikeCutMatters;
            this.globalMaxReg = 2 * tagCount; // at least the working + final register blocks
            this.finalRegBase = finalRegBase;
        }
    }
}
