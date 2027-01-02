package io.github.jemmix.tdfa.core.dfa;

import io.github.jemmix.tdfa.core.tnfa.Tnfa;

/**
 * The artifact's structural checks — array lengths, range order and
 * targets, ops-block termination and op codes, assertion-mask bits, the
 * prefix-max table, the final-register block, the gate order and the
 * partial-whole side table — run here, over the compiled corpus
 * ({@link TdfaArtifactSweepTest}) and over hand-built arrays
 * (TdfaValidateHardeningTest). They used to ride the {@code Tdfa}
 * constructor, re-walking every compile's own output on the match-free
 * but hot-enough compile path; the shipped constructor keeps only the
 * {@code posFlagCells} contract. The checks are the constructor's
 * verbatim, so any compiler regression that would have thrown there throws
 * here instead.
 */
final class TdfaArtifactVerifier {

    private TdfaArtifactVerifier() {
    }

    /** Every structural check, over one compiled (or hand-built) artifact. */
    static void verify(Tdfa t) {
        validate(t.startState, t.stateCount, t.stateMeta, t.stateBase, t.stateFinalOpsOff, t.stateFinalOpsByMask,
            t.ranges, t.entryHiPrefix, t.ops, t.stateEntryMask, t.stateAcceptMask, t.registerCount, t.finalRegBase,
            t.tagCount, t.multiValued, t.posFlagCells);
        validateGateOrder(t.gateOrder, t.cyclicGates, t.posFlagCells);
        if (t.wholeRanges != null) {
            validateWhole(t.stateCount, t.wholeRanges, t.wholeBase, t.wholeCount, t.wholeHiPrefix, t.ops,
                t.finalRegBase, t.tagCount, t.multiValued, t.posFlagCells);
        }
    }

    /**
     * The assertion-mask bits an artifact with {@code posFlagCells} cells
     * may carry: the six universal bits on every artifact; FINAL_END (bit
     * 64) on 128-cell ones; PREV_MATCH_END (bit 128, {@code \G}) on 256-cell
     * ones (which also cover FINAL_END — the cell index is the posFlags
     * value); and the dialect-specific end anchors on the wider ones.
     */
    static int allowedMaskBits(int posFlagCells) {
        return 0x3F | (posFlagCells >= 128 ? Tnfa.FINAL_END : 0) | (posFlagCells >= 256 ? Tnfa.PREV_MATCH_END : 0)
            | (posFlagCells >= 512 ? Tnfa.GRAPH_BOUNDARY : 0)
            | (posFlagCells >= 1024 ? (Tnfa.BEGIN_TEXT_UNIX | Tnfa.END_TEXT_UNIX | Tnfa.FINAL_END_UNIX) : 0)
            | (posFlagCells >= 8192 ? (Tnfa.BEGIN_TEXT_OTHER | Tnfa.END_TEXT_OTHER | Tnfa.FINAL_END_OTHER) : 0);
    }

    /** {@link #gateOrder} invariants: null (nothing to order, and then
     *  no cyclic gate either) or distinct single known gate bits; the
     *  cyclic gates are among them. */
    static void validateGateOrder(int[] gateOrder, int cyclicGates, int posFlagCells) {
        if (gateOrder == null) {
            if (cyclicGates != 0) {
                throw new IllegalStateException("tdfa: cyclic gates " + cyclicGates + " without a gate order");
            }
            return;
        }
        int allowedMaskBits = allowedMaskBits(posFlagCells);
        int placed = 0;
        for (int bit : gateOrder) {
            if (bit == 0 || (bit & (bit - 1)) != 0) {
                throw new IllegalStateException("tdfa: gate order entry " + bit + " is not a single gate bit");
            }
            if ((bit & allowedMaskBits) == 0) {
                throw new IllegalStateException(
                    "tdfa: gate order entry " + bit + " is not an assertion-mask bit (cells=" + posFlagCells + ")");
            }
            if ((placed & bit) != 0) {
                throw new IllegalStateException("tdfa: gate order repeats gate bit " + bit);
            }
            placed |= bit;
        }
        if ((cyclicGates & ~placed) != 0) {
            throw new IllegalStateException("tdfa: cyclic gates " + cyclicGates + " outside the gate order " + placed);
        }
    }

    /**
     * Construction-time invariants of the packed flat arrays. O(states +
     * entries + ops) once per compile; never on the match path.
     *
     * <ul>
     *   <li>startState inside the state space; per-state arrays exactly
     *       {@code stateCount} long; hi-prefix table exactly one cell per
     *       range entry</li>
     *   <li>per-state range entries: in bounds, codepoint domain, lo ascending
     *       (the runners' binary search depends on it), prefix-max consistent</li>
     *   <li>transition targets within the state space (dead marker is exactly
     *       {@code -1}); ops offsets within ops and blocks Tdfa.OP_END-terminated</li>
     *   <li>assertion masks limited to the defined bits (the six universal
     *       ones, plus FINAL_END on 128+-cell artifacts and PREV_MATCH_END
     *       on 256-cell ones); accept ⊆ entry</li>
     *   <li>final-register block {@code [finalRegBase, finalRegBase+tagCount)}
     *       fits the register file (dedicated final slots — coalescing finals
     *       with working registers corrupts the MatchResult readout)</li>
     * </ul>
     */
    static void validate(int startState, int stateCount, int[] stateMeta, int[] stateBase, int[] stateFinalOpsOff,
        int[] stateFinalOpsByMask, int[] ranges, int[] entryHiPrefix, int[] ops, int[] stateEntryMask,
        int[] stateAcceptMask, int registerCount, int finalRegBase, int tagCount, boolean multiValued,
        int posFlagCells) {
        if (posFlagCells < 64 || posFlagCells > 32768 || Integer.bitCount(posFlagCells) != 1) {
            throw new IllegalStateException(
                "tdfa: posFlagCells must be a power of two in [64, 32768], got " + posFlagCells);
        }
        int allowedMaskBits = allowedMaskBits(posFlagCells);
        int entries = ranges.length / 5;
        if (startState < 0 || startState >= stateCount) {
            throw new IllegalStateException(
                "tdfa: startState " + startState + " outside state space [0," + stateCount + ")");
        }
        if (stateAcceptMask.length != stateCount) {
            throw new IllegalStateException(
                "tdfa: stateAcceptMask length " + stateAcceptMask.length + " != stateCount " + stateCount);
        }
        if (stateMeta.length != stateCount) {
            throw new IllegalStateException(
                "tdfa: stateMeta length " + stateMeta.length + " != stateCount " + stateCount);
        }
        if (stateBase.length != stateCount) {
            throw new IllegalStateException(
                "tdfa: stateBase length " + stateBase.length + " != stateCount " + stateCount);
        }
        if (stateFinalOpsOff.length != stateCount) {
            throw new IllegalStateException(
                "tdfa: stateFinalOpsOff length " + stateFinalOpsOff.length + " != stateCount " + stateCount);
        }
        if (stateEntryMask.length != stateCount) {
            throw new IllegalStateException(
                "tdfa: stateEntryMask length " + stateEntryMask.length + " != stateCount " + stateCount);
        }
        if (entryHiPrefix.length != entries) {
            throw new IllegalStateException(
                "tdfa: entryHiPrefix length " + entryHiPrefix.length + " != range entries " + entries);
        }
        for (int s = 0; s < stateCount; s++) {
            int meta = stateMeta[s];
            int cnt = Tdfa.rangeCount(meta);
            int base = stateBase[s];
            if (base < 0 || base + cnt > entries) {
                throw new IllegalStateException("tdfa: state " + s + " range base/count out of bounds" + " (base="
                    + base + ", cnt=" + cnt + ", entries=" + entries + ")");
            }
            int prevLo = -1;
            int prefixHi = -1;
            for (int i = 0; i < cnt; i++) {
                int o = (base + i) * 5;
                int lo = ranges[o], hi = ranges[o + 1], target = ranges[o + 2], opsOff = ranges[o + 3],
                    mask = ranges[o + 4];
                if (lo < 0 || hi > 0x10FFFF || lo > hi) {
                    throw new IllegalStateException(
                        "tdfa: state " + s + " entry " + i + " outside codepoint domain [" + lo + "," + hi + "]");
                }
                if (lo < prevLo) {
                    throw new IllegalStateException("tdfa: state " + s + " entries not lo-ascending at " + i);
                }
                prevLo = lo;
                if (target >= stateCount) {
                    throw new IllegalStateException(
                        "tdfa: state " + s + " entry " + i + " target " + target + " beyond state count " + stateCount);
                }
                if (target < -1) {
                    throw new IllegalStateException(
                        "tdfa: state " + s + " entry " + i + " target " + target + " < -1 (dead marker is exactly -1)");
                }
                if (opsOff != 0) {
                    checkOpsBlock(s, i, opsOff, ops, false, finalRegBase, tagCount, multiValued);
                }
                if ((mask & ~allowedMaskBits) != 0) {
                    throw new IllegalStateException("tdfa: state " + s + " entry " + i
                        + " unknown assertion-mask bits (mask=" + mask + " cells=" + posFlagCells + ")");
                }
                prefixHi = Math.max(prefixHi, hi);
                if (entryHiPrefix[base + i] != prefixHi) {
                    throw new IllegalStateException(
                        "tdfa: state " + s + " entry " + i + " prefix-max invariant broken");
                }
            }
            if ((stateEntryMask[s] & ~allowedMaskBits) != 0) {
                throw new IllegalStateException("tdfa: state " + s + " entry mask has unknown bits");
            }
            int fops = stateFinalOpsOff[s];
            if (fops != 0 && (fops < 0 || fops >= ops.length)) {
                throw new IllegalStateException("tdfa: state " + s + " final-ops offset out of bounds");
            }
            if (fops != 0) {
                checkOpsBlock(s, -1, fops, ops, true, finalRegBase, tagCount, multiValued);
            }
        }
        if (stateFinalOpsByMask != null) {
            if (stateFinalOpsByMask.length != stateCount * posFlagCells) {
                throw new IllegalStateException("tdfa: final-ops-by-mask table must be stateCount*" + posFlagCells);
            }
            for (int i = 0; i < stateFinalOpsByMask.length; i++) {
                int cell = stateFinalOpsByMask[i];
                // -1 = no accept under that posFlags; otherwise an ops offset
                // (0 = the reserved empty block: accept fires, no ops).
                if (cell < -1 || cell >= ops.length) {
                    throw new IllegalStateException("tdfa: final-ops-by-mask cell out of bounds: " + cell);
                }
            }
        }
        if (tagCount > 0 && (finalRegBase < 0 || finalRegBase + tagCount > registerCount)) {
            throw new IllegalStateException("tdfa: final-register block [" + finalRegBase + ","
                + (finalRegBase + tagCount) + ") exceeds register file of " + registerCount);
        }
    }

    /**
     * Structural check of one ops block at {@code opsOff}: in bounds and
     * Tdfa.OP_END-terminated on its stride-3 grid (an unterminated block would
     * otherwise run off {@code ops} as a bare AIOOBE far from the corruption),
     * every op code from the defined set, and append ops only on
     * multi-valued artifacts (a stray append on a single-valued artifact
     * would hit a null runtime tree).
     * For transition blocks ({@code isFinal == false}) with tags: finals are
     * final-ops-only — transition ops writing the final block would let dead
     * paths clobber accept-time values (runners apply φ eagerly at
     * accept-record).
     */
    static void checkOpsBlock(int s, int i, int opsOff, int[] ops, boolean isFinal, int finalRegBase, int tagCount,
        boolean multiValued) {
        if (opsOff < 0 || opsOff >= ops.length) {
            throw new IllegalStateException(
                "tdfa: state " + s + (isFinal ? " final-ops" : " entry " + i) + " ops offset out of bounds");
        }
        int j = opsOff;
        while (true) {
            if (j >= ops.length) {
                throw new IllegalStateException("tdfa: state " + s + (isFinal ? " final-ops" : " entry " + i)
                    + " ops block at " + opsOff + " not OP_END-terminated within ops");
            }
            if (ops[j] == Tdfa.OP_END) {
                break;
            }
            if (j + 2 >= ops.length) {
                throw new IllegalStateException("tdfa: state " + s + (isFinal ? " final-ops" : " entry " + i)
                    + " ops block at " + opsOff + " not OP_END-terminated within ops");
            }
            int opc = ops[j];
            if (opc != Tdfa.OP_SET_POS && opc != Tdfa.OP_SET_NIL && opc != Tdfa.OP_COPY
                && (opc != Tdfa.OP_APPEND_POS || !multiValued)) {
                throw new IllegalStateException(
                    "tdfa: state " + s + (isFinal ? " final-ops" : " entry " + i) + " unknown register op code " + opc);
            }
            int dst = ops[j + 1];
            if (!isFinal && tagCount > 0 && dst >= finalRegBase && dst < finalRegBase + tagCount) {
                throw new IllegalStateException("tdfa: state " + s + " entry " + i
                    + " transition op writes final register " + dst + " — final block is final-ops-only");
            }
            j += 3;
        }
    }

    /**
     * Construction-time invariants of the partial-whole side table (the
     * same shape of checks {@link #validate} runs over the pruned ranges;
     * the whole walk's dispatch reads these arrays exactly like the find
     * walk reads {@code ranges}).
     */
    static void validateWhole(int stateCount, int[] wholeRanges, int[] wholeBase, int[] wholeCount, int[] wholeHiPrefix,
        int[] ops, int finalRegBase, int tagCount, boolean multiValued, int posFlagCells) {
        int allowedMaskBits = 0x3F;
        for (int bit : new int[]{Tnfa.FINAL_END, Tnfa.PREV_MATCH_END, Tnfa.GRAPH_BOUNDARY, Tnfa.BEGIN_TEXT_UNIX,
            Tnfa.END_TEXT_UNIX, Tnfa.FINAL_END_UNIX, Tnfa.BEGIN_TEXT_OTHER, Tnfa.END_TEXT_OTHER,
            Tnfa.FINAL_END_OTHER}) {
            allowedMaskBits |= bit < posFlagCells ? bit : 0;
        }
        if (wholeBase == null || wholeCount == null || wholeHiPrefix == null) {
            throw new IllegalStateException("tdfa: partial-whole side table present but incomplete");
        }
        if (wholeBase.length != stateCount || wholeCount.length != stateCount) {
            throw new IllegalStateException("tdfa: wholeBase/wholeCount length != stateCount");
        }
        int entries = wholeRanges.length / 5;
        if (wholeHiPrefix.length != entries) {
            throw new IllegalStateException(
                "tdfa: wholeHiPrefix length " + wholeHiPrefix.length + " != whole entries " + entries);
        }
        for (int s = 0; s < stateCount; s++) {
            int base = wholeBase[s];
            if (base < 0) {
                if (wholeCount[s] != 0) {
                    throw new IllegalStateException(
                        "tdfa: whole state " + s + " has no base but count " + wholeCount[s]);
                }
                continue;
            }
            int cnt = wholeCount[s];
            if (base + cnt > entries) {
                throw new IllegalStateException("tdfa: whole state " + s + " base/count out of bounds (base=" + base
                    + ", cnt=" + cnt + ", entries=" + entries + ")");
            }
            int prevLo = -1;
            int prefixHi = -1;
            for (int i = 0; i < cnt; i++) {
                int o = (base + i) * 5;
                int lo = wholeRanges[o], hi = wholeRanges[o + 1], target = wholeRanges[o + 2],
                    opsOff = wholeRanges[o + 3], mask = wholeRanges[o + 4];
                if (lo < 0 || hi > 0x10FFFF || lo > hi) {
                    throw new IllegalStateException(
                        "tdfa: whole state " + s + " entry " + i + " outside codepoint domain [" + lo + "," + hi + "]");
                }
                if (lo < prevLo) {
                    throw new IllegalStateException("tdfa: whole state " + s + " entries not lo-ascending at " + i);
                }
                prevLo = lo;
                if (target >= stateCount) {
                    throw new IllegalStateException("tdfa: whole state " + s + " entry " + i + " target " + target
                        + " beyond state count " + stateCount);
                }
                if (target < -1) {
                    throw new IllegalStateException(
                        "tdfa: whole state " + s + " entry " + i + " target " + target + " < -1 (dead marker)");
                }
                if (opsOff != 0) {
                    checkOpsBlock(s, i, opsOff, ops, false, finalRegBase, tagCount, multiValued);
                }
                if ((mask & ~allowedMaskBits) != 0) {
                    throw new IllegalStateException("tdfa: whole state " + s + " entry " + i
                        + " unknown assertion-mask bits (mask=" + mask + " cells=" + posFlagCells + ")");
                }
                prefixHi = Math.max(prefixHi, hi);
                if (wholeHiPrefix[base + i] != prefixHi) {
                    throw new IllegalStateException(
                        "tdfa: whole state " + s + " entry " + i + " prefix-max invariant broken");
                }
            }
        }
    }
}
