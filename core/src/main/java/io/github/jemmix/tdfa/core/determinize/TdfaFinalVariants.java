package io.github.jemmix.tdfa.core.determinize;

import io.github.jemmix.tdfa.core.dfa.DfaStateBuilder;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.IntFunction;

import static io.github.jemmix.tdfa.core.dfa.Tdfa.OP_APPEND_POS;
import static io.github.jemmix.tdfa.core.dfa.Tdfa.OP_COPY;
import static io.github.jemmix.tdfa.core.dfa.Tdfa.OP_SET_NIL;
import static io.github.jemmix.tdfa.core.dfa.Tdfa.OP_SET_POS;

/**
 * Final-ops (φ-function) variant solving + transition-op register allocation.
 * The {@code owner} back-reference carries the shared determinization
 * context (registers, tag histories, meter).
 *
 * <p><b>Multi-valued compiles</b> (BT22 §3.1, {@code owner.multi}): every
 * POSITIVE history occurrence of a tag contributes an
 * {@link io.github.jemmix.tdfa.core.dfa.Tdfa#OP_APPEND_POS} op (the paper's {@code i ← j·h} append — negative
 * tags never enter histories; the engine's re2j capture contract keeps a
 * value once set, so multi-valued lists record only real participations)
 * instead of the last-sign reduction, and φ REPLACES the final register
 * (COPY-then-append from the working register — idempotent under the
 * eager re-application at every accept, which plain appending would not
 * be). Append chains dedup as whole chains — the leading
 * {@code (dst, src)} triple identifies the chain (dst is vmap-keyed by
 * exactly the RHS), and repeated triples WITHIN a chain are genuine
 * (consecutive same-sign occurrences), so per-triple dedup would drop
 * real appends.
 */
final class TdfaFinalVariants {
    final TdfaCompiler owner;
    /**
     * Per-source-state (tag, sign) → register, flat int[2*tags]; null until first use.
     */
    final List<int[]> sourceVmaps = new ArrayList<>();
    /**
     * Multi-valued twin of {@link #sourceVmaps}: per-source-state
     * (history, src register, tag) → register. The RHS of a multi-valued
     * op is the pair (current register, the tag's history projection), so
     * the vmap key must cover both — a flat int[2*tags] cannot.
     */
    final List<MultiVmap> sourceMultiVmaps = new ArrayList<>();

    TdfaFinalVariants(TdfaCompiler owner) {
        this.owner = owner;
    }

    /**
     * Allocate registers and emit ops for the transition. {@code vmaps} is per-source-state
     * to allow sharing registers across transitions out of the same state with identical RHS.
     * {@code nextReg} is bumped globally so registers are unique across states.
     */
    int[] transitionRegops(List<Config> configs, int sourceStateId) {
        owner.meter.tick();
        // Tagless patterns (count-model usage, the giant bounded-repeat DFAs):
        // no registers exist, so transitions carry no ops — nothing to do.
        if (owner.tags == 0) {
            return TdfaCompiler.EMPTY;
        }
        if (owner.multi) {
            return transitionRegopsMulti(configs, sourceStateId);
        }
        // vmap is keyed (tag, sign) — a flat int[2*tags] per source state,
        // shared across that state's symbol transitions (register
        // assignments are stable per source). A boxed
        // HashMap<Long,Integer> per state would become a top profile
        // entry.
        while (sourceVmaps.size() <= sourceStateId) {
            sourceVmaps.add(null);
        }
        int[] vmap = sourceVmaps.get(sourceStateId);
        if (vmap == null) {
            vmap = new int[2 * owner.tags];
            sourceVmaps.set(sourceStateId, vmap);
        }
        List<int[]> opList = new ArrayList<>();
        // Per-tag LAST history sign: cached per hash-consed history id
        // (HistTable.lastSign) — a rescan of each config's sequence
        // content would be the transition-regop hot spot.
        for (int ci = 0; ci < configs.size(); ci++) {
            Config c = configs.get(ci);
            if (c.h == HistTable.EMPTY_ID) {
                continue;
            }
            int[] last = owner.hist.lastSign(c.h, owner.tags);
            int[] newRegs = c.regs.clone();
            for (int t = 1; t <= owner.tags; t++) {
                int l = last[t - 1];
                if (l == 0) {
                    continue;
                } // tag has no history entry
                int slot = 2 * (t - 1) + (l == TdfaCompiler.TAG_POS ? 0 : 1);
                int reg = vmap[slot];
                if (reg == 0) {
                    reg = vmap[slot] = owner.nextReg++;
                }
                // Per-transition dedup (paper "if op not in O"): opList is
                // bounded by 2*tags distinct (reg, sign) ops — a linear
                // scan beats a boxed HashSet.
                boolean dup = false;
                for (int[] o : opList) {
                    if (o[1] == reg && o[0] == (l == TdfaCompiler.TAG_POS ? OP_SET_POS : OP_SET_NIL)) {
                        dup = true;
                        break;
                    }
                }
                if (!dup) {
                    if (l == TdfaCompiler.TAG_POS) {
                        opList.add(new int[]{OP_SET_POS, reg, 0});
                    } else {
                        opList.add(new int[]{OP_SET_NIL, reg, 0});
                    }
                }
                newRegs[t - 1] = reg;
            }
            // The register rebuild must carry the fork bits: this runs on
            // the kernel's closure AFTER the fork rule stamped it, and the
            // rebuilt config becomes the REGISTERED kernel's member —
            // dropping forkArr here silently disables the rule for every
            // TAGGED pattern (any capture), which is exactly where the
            // give-back witnesses live.
            configs.set(ci, new Config(c.state, newRegs, c.h, c.l, c.emptyMask, c.pri, c.forkArr));
        }
        return flatten(opList);
    }

    /**
     * Multi-valued transition regops: one append chain per (config, tag)
     * whose INHERITED history {@code h} mentions the tag — every
     * occurrence appends its sign, so a repeated group keeps its whole
     * offset sequence, in order, in one register. The chain's destination
     * is keyed by the full RHS {@code (h, r[t], t)} — equal RHS share a
     * register and (deduped) one chain.
     */
    private int[] transitionRegopsMulti(List<Config> configs, int sourceStateId) {
        while (sourceMultiVmaps.size() <= sourceStateId) {
            sourceMultiVmaps.add(null);
        }
        MultiVmap vmap = sourceMultiVmaps.get(sourceStateId);
        if (vmap == null) {
            vmap = new MultiVmap();
            sourceMultiVmaps.set(sourceStateId, vmap);
        }
        List<int[]> opList = new ArrayList<>();
        for (int ci = 0; ci < configs.size(); ci++) {
            Config c = configs.get(ci);
            if (c.h == HistTable.EMPTY_ID) {
                continue;
            }
            int[] h = owner.hist.content(c.h);
            int[] newRegs = c.regs.clone();
            for (int t = 1; t <= owner.tags; t++) {
                if (!mentions(h, t)) {
                    continue;
                }
                int src = c.regs[t - 1];
                int dst = vmap.get(c.h, src, t, owner);
                if (!chainPresent(opList, dst, src)) {
                    int prev = src;
                    for (int v : h) {
                        if (v != t) {
                            continue;
                        }
                        opList.add(new int[]{OP_APPEND_POS, dst, prev});
                        prev = dst;
                    }
                }
                newRegs[t - 1] = dst;
            }
            // Same as the single-valued path: the fork bits must ride the
            // register rebuild or every tagged kernel loses the fork rule.
            configs.set(ci, new Config(c.state, newRegs, c.h, c.l, c.emptyMask, c.pri, c.forkArr));
        }
        return flatten(opList);
    }

    /** Whether {@code seq} mentions tag {@code t} (histories are positive-only). */
    private static boolean mentions(int[] seq, int t) {
        for (int v : seq) {
            if (v == t) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whole-chain dedup: the chain writing {@code dst} from {@code src}
     * was already emitted iff its leading triple is present (dst is keyed
     * by exactly that RHS, so no other chain can produce it).
     */
    private static boolean chainPresent(List<int[]> opList, int dst, int src) {
        for (int[] o : opList) {
            if (o[0] == OP_APPEND_POS && o[1] == dst && o[2] == src) {
                return true;
            }
        }
        return false;
    }

    int[] finalRegops(List<Config> configs, int[] cutPairs) {
        if (owner.tags == 0) {
            return TdfaCompiler.EMPTY;
        }
        for (Config c : configs) {
            if (c.state == owner.nfa.accept) {
                // the uniform block: overrides alive at every runtime mask
                // (mask-0 entries — the variant machinery forces the table
                // when any cut carries assertions)
                return finalRegopsOf(c, cutPairs, 0);
            }
        }
        return TdfaCompiler.EMPTY;
    }

    /**
     * Position-aware φ variants for one accepting state. A DFA state may
     * merge several accept configs of different priority whose zero-width
     * assertions differ; the tag-value winner is the highest-priority
     * accept config ALIVE under the runtime posFlags. When the winner is
     * the same config for all masks the state is uniform (the common
     * case — the first accept config is unconditional) and nothing is
     * stored. Otherwise the per-mask winners' op lists (deduped) land in
     * {@code finalOpsVariants} with {@code finalMaskVariant} as the
     * [posFlagCells] selector; materialization turns them into
     * {@code stateFinalOpsByMask}.
     */
    void computeFinalVariants(DfaStateBuilder sb, List<Config> cfgs, int[] cutPairs) {
        int n = cfgs.size();
        int[] st = new int[n], mk = new int[n];
        for (int i = 0; i < n; i++) {
            st[i] = cfgs.get(i).state;
            mk[i] = cfgs.get(i).emptyMask;
        }
        computeFinalVariants(sb, st, mk, cfgs::get, cutPairs);
    }

    /**
     * Packed (tagless) form: boxed closures are released, only
     * (state, emptyMask) pairs remain — all the aliveness computation
     * needs (finalRegopsOf returns empty ops when tags==0).
     */
    void computeFinalVariantsPacked(DfaStateBuilder sb, int[] pk) {
        int n = pk.length / 3;
        int[] st = new int[n], mk = new int[n];
        for (int i = 0; i < n; i++) {
            st[i] = pk[i * 3];
            mk[i] = pk[i * 3 + 1];
        }
        computeFinalVariants(sb, st, mk, i -> null, null); // tagless: no registers, no cut pairs
    }

    void computeFinalVariants(DfaStateBuilder sb, int[] st, int[] mk, IntFunction<Config> at, int[] cutPairs) {
        int cells = owner.posFlagCells;
        owner.meter.tick((long) cells * st.length); // cells masks × n aliveness scan — budget-visible
        int[] winner = new int[cells];
        boolean uniform = true;
        for (int M = 0; M < cells; M++) {
            int w = -1;
            for (int i = 0; i < st.length; i++) {
                if (st[i] != owner.nfa.accept) {
                    continue;
                }
                if ((mk[i] & ~M) == 0) {
                    w = i;
                    break;
                }
            }
            winner[M] = w;
            if (M > 0 && w != winner[0]) {
                uniform = false;
            }
        }
        // Sub-family B override uniformity: a cut tag with an assertion
        // mask A is alive only at M ⊇ A — dead at M=0, so the override
        // SET differs across masks unless EVERY cut tag has a mask-0
        // entry (alive at M=0 ⇒ alive at every M). Non-uniform overrides
        // force the variant table even when the winner config is uniform.
        if (uniform && !overrideAliveEverywhere(cutPairs)) {
            uniform = false;
        }
        if (Boolean.getBoolean("tdfa.debug.finals") && owner.tags > 0) {
            for (int i = 0; i < st.length; i++) {
                if (st[i] != owner.nfa.accept) {
                    continue;
                }
                Config c = at.apply(i);
                if (c == null) {
                    continue;
                } // packed (tagless) kernel
                StringBuilder h = new StringBuilder("cfg[" + i + "] mask=" + c.emptyMask + " l:");
                int[] last = owner.hist.lastSign(c.l, owner.tags);
                for (int t = 1; t <= owner.tags; t++) {
                    h.append(" t").append(t)
                        .append(last[t - 1] == 0 ? "Ø" : (last[t - 1] == TdfaCompiler.TAG_POS ? "P" : "N"));
                }
                System.err.println("  [finals] " + h + "  winner(M63)=" + winner[63] + " winner(M0)=" + winner[0]);
            }
        }
        if (uniform) {
            return; // the uniform block (finalOpsArr) already carries the overrides
        }
        List<int[]> variants = new ArrayList<>();
        int[] maskVariant = new int[cells];
        // The per-cell WINNER's gate mask (E9/E3: acceptGate's answer —
        // -1 no accept in this cell, 0 the winner accepts ungated, else
        // its required gates). A state whose accept configs MIX a gated
        // and an ungated variant (\b{g}?: the boundary branch and the
        // skip) has no state-level mask: the intersection is 0, which
        // read as "ungated" loses the gated winner's held-gate flags at
        // the cell where it wins. Uniform states need no row — the
        // winner is one config everywhere alive, every other accept
        // config's mask is a superset, so the intersection IS the
        // winner's mask and the state-level formula stays exact.
        int[] gateVariant = new int[cells];
        for (int M = 0; M < cells; M++) {
            int w = winner[M];
            if (w < 0) {
                maskVariant[M] = -1;
                gateVariant[M] = -1;
                continue;
            }
            gateVariant[M] = mk[w];
            int[] opsArr = finalRegopsOf(at.apply(w), cutPairs, M);
            int v = -1;
            for (int k = 0; k < variants.size(); k++) {
                if (Arrays.equals(variants.get(k), opsArr)) {
                    v = k;
                    break;
                }
            }
            if (v < 0) {
                variants.add(opsArr);
                v = variants.size() - 1;
            }
            maskVariant[M] = v;
        }
        sb.finalOpsVariants = variants.toArray(new int[0][]);
        sb.finalMaskVariant = maskVariant;
        sb.finalGateVariant = gateVariant;
    }

    /**
     * φ ops for ONE accept config: per tag, COPY its working register, or
     * SET_POS/SET_NIL from its tag history. Multi-valued compiles REPLACE
     * the final register with {@code r[t]·l_t}: COPY first, then one append
     * per history occurrence — re-running the block at a later accept
     * recomputes the same sequence instead of growing it (eager φ
     * idempotence).
     *
     * <p>Family 6 (the EMPTY_ITERATION_SPANS axis, unset side), two
     * override families:
     * <ul>
     * <li><b>A — dissolve</b> ({@code owner.nfa.dissolvedTags}): a
     * DISSOLVED tag overrides to unconditional SET_NIL — java's
     * {@code GroupCurly} rolls the zero-width iteration back to the
     * pre-curly bounds in every accept context. The multi-valued twin
     * sets the tree head to the empty sequence (a dissolved group appends
     * no participation — the 4a decision).</li>
     * <li><b>B — surface</b> ({@code cutPairs}, the state's cut records):
     * a tag whose zero-width re-entry died at the closure's subsumption
     * cut overrides to SET_POS at the accept position — java's
     * {@code Prolog}+{@code Loop} reports that final zero-width
     * iteration. Alive under runtime posFlags {@code M} iff some cut path
     * recorded for the tag has {@code mask ⊆ M}; the multi-valued twin
     * appends one participation (COPY + history appends + APPEND of the
     * accept pos — the 4a decision). The override covers the group's
     * whole pair (the open tag's write died inside the same cut
     * path).</li>
     * </ul>
     *
     * <p>Axis set: both sets null/absent, byte-for-byte the old ops.
     */
    int[] finalRegopsOf(Config c, int[] cutPairs, int m) {
        if (owner.tags == 0) {
            return TdfaCompiler.EMPTY;
        }
        boolean[] dissolved = owner.nfa.dissolvedTags;
        List<int[]> opList = new ArrayList<>();
        if (owner.multi) {
            int[] l = owner.hist.content(c.l);
            for (int t = 1; t <= owner.tags; t++) {
                int dst = owner.finalRegisters[t - 1];
                if (dissolved != null && dissolved[t]) {
                    opList.add(new int[]{OP_SET_NIL, dst, 0});
                    continue;
                }
                opList.add(new int[]{OP_COPY, dst, c.regs[t - 1]});
                int prev = dst;
                for (int v : l) {
                    if (v != t) {
                        continue;
                    }
                    opList.add(new int[]{OP_APPEND_POS, dst, prev});
                    prev = dst;
                }
                if (surfaceOverride(cutPairs, t, m) && mentions(l, 2 * ((t + 1) / 2))) {
                    opList.add(new int[]{OP_APPEND_POS, dst, dst}); // the surfaced participation = pos
                }
            }
            return flatten(opList);
        }
        int[] lastSign = owner.hist.lastSign(c.l, owner.tags);
        for (int t = 1; t <= owner.tags; t++) {
            int dst = owner.finalRegisters[t - 1];
            if (dissolved != null && dissolved[t]) {
                opList.add(new int[]{OP_SET_NIL, dst, 0});
                continue;
            }
            if (surfaceOverride(cutPairs, t, m) && lastSign[2 * ((t + 1) / 2) - 1] == TdfaCompiler.TAG_POS) {
                opList.add(new int[]{OP_SET_POS, dst, 0}); // the surfaced final iteration = the accept position
                continue;
            }
            if (lastSign[t - 1] == 0) {
                opList.add(new int[]{OP_COPY, dst, c.regs[t - 1]});
            } else {
                int last = lastSign[t - 1];
                if (last == TdfaCompiler.TAG_POS) {
                    opList.add(new int[]{OP_SET_POS, dst, 0});
                } else {
                    opList.add(new int[]{OP_SET_NIL, dst, 0});
                }
            }
        }
        return flatten(opList);
    }

    /**
     * Whether tag {@code t} (of the group marked by a recorded cut close
     * tag — the pair overrides together) surfaces at runtime posFlags
     * {@code m}: some cut path for the tag carried assertions
     * {@code ⊆ m}. {@code cutPairs} is the state's flattened
     * {@code (tag, mask)} list; null/absent means no cut. The caller's
     * WINNER-LINE test gates the use: the override lands only when the
     * winner's own lookahead carries the pair's CLOSE tag POS — the
     * winner's line completed an iteration at the accept position (the
     * 4d audit: the cut of a LOWER-priority line — or one behind a
     * consuming tail — must not clobber the winner's already-correct
     * report; the tail shapes are the family's documented residual).
     */
    private static boolean surfaceOverride(int[] cutPairs, int t, int m) {
        if (cutPairs == null) {
            return false;
        }
        int close = 2 * ((t + 1) / 2); // the pair's close tag (even)
        for (int i = 0; i < cutPairs.length; i += 2) {
            if (cutPairs[i] == close && (cutPairs[i + 1] & ~m) == 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * Sub-family B uniformity: every distinct cut tag has a mask-0 entry
     * (alive at M=0, hence at every runtime posFlags). Null/empty pairs
     * are trivially uniform.
     */
    private static boolean overrideAliveEverywhere(int[] cutPairs) {
        if (cutPairs == null) {
            return true;
        }
        for (int i = 0; i < cutPairs.length; i += 2) {
            int tag = cutPairs[i];
            boolean zero = false;
            for (int j = 0; j < cutPairs.length; j += 2) {
                if (cutPairs[j] == tag && cutPairs[j + 1] == 0) {
                    zero = true;
                    break;
                }
            }
            if (!zero) {
                return false;
            }
        }
        return true;
    }

    int[] flatten(List<int[]> opList) {
        int[] flat = new int[opList.size() * 3];
        for (int i = 0; i < opList.size(); i++) {
            int[] op = opList.get(i);
            flat[i * 3] = op[0];
            flat[i * 3 + 1] = op[1];
            flat[i * 3 + 2] = op[2];
        }
        return flat;
    }

    /**
     * Primitive open-addressing map (history id, src register, tag) →
     * destination register for multi-valued transition regops. Parallel
     * int arrays with exact triple comparison — the key space cannot pack
     * into one long (history ids and register ids both grow past 2^20 on
     * real compiles), and a boxed key would allocate per lookup on the
     * determinizer's per-transition path.
     */
    private static final class MultiVmap {
        private int[] hKey = new int[16];
        private int[] sKey = new int[16];
        private int[] tKey = new int[16];
        private int[] val = new int[16];
        private int mask = 15;
        private int size;

        int get(int h, int s, int t, TdfaCompiler owner) {
            int i = spread(h, s, t) & mask;
            while (val[i] != 0) {
                if (hKey[i] == h && sKey[i] == s && tKey[i] == t) {
                    return val[i];
                }
                i = (i + 1) & mask;
            }
            int reg = owner.nextReg++;
            hKey[i] = h;
            sKey[i] = s;
            tKey[i] = t;
            val[i] = reg;
            if (++size * 4 > (mask + 1) * 3) {
                grow();
            }
            return reg;
        }

        private void grow() {
            int n = (mask + 1) * 2;
            int[] nh = new int[n], ns = new int[n], nt = new int[n], nv = new int[n];
            int nMask = n - 1;
            for (int i = 0; i <= mask; i++) {
                if (val[i] == 0) {
                    continue;
                }
                int j = spread(hKey[i], sKey[i], tKey[i]) & nMask;
                while (nv[j] != 0) {
                    j = (j + 1) & nMask;
                }
                nh[j] = hKey[i];
                ns[j] = sKey[i];
                nt[j] = tKey[i];
                nv[j] = val[i];
            }
            hKey = nh;
            sKey = ns;
            tKey = nt;
            val = nv;
            mask = nMask;
        }

        private static int spread(int h, int s, int t) {
            int k = h * 1000003 + s * 7919 + t;
            k ^= k >>> 13;
            k *= 0x5BD1E995;
            return k ^ (k >>> 15);
        }
    }
}
