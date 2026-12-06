package com.pzoptimizer;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import zombie.core.skinnedmodel.advancedanimation.AnimCondition;
import zombie.core.skinnedmodel.advancedanimation.AnimNode;
import zombie.core.skinnedmodel.advancedanimation.AnimState;
import zombie.core.skinnedmodel.advancedanimation.AnimationVariableSource;

/**
 * Every state of the game's AnimSets, parsed with the game's own AnimNode.Parse and ordered by AnimState.addNode:
 * getAnimNodes with the memo on must pick exactly the nodes it picks with the memo off, for random variable values
 * (values the conditions test for, near misses, missing variables, callback variables). Then timing on zombie states.
 */
public final class AnimMemoCheck {
    public static void main(String[] args) {
        try {
            zombie.GameWindow.gameThread = Thread.currentThread();
            System.exit(run(args));
        } catch (Throwable t) {
            t.printStackTrace(System.out);
            System.exit(1);
        }
    }

    private static final class StateCase {
        final String name;
        final AnimState state = new AnimState();
        // variable name -> conditions on it
        final Map<String, List<AnimCondition>> vars = new LinkedHashMap<>();
        StateCase(String name) { this.name = name; }
    }

    private static int run(String[] animSets) throws Exception {
        int bad = 0;
        if (AnimMemoAgent.failure != null) {
            System.out.println("FAIL transformer: " + AnimMemoAgent.failure);
            bad++;
        }
        List<StateCase> states = load(animSets);
        System.out.println((AnimMemoAgent.patched ? "ok   " : "FAIL ") + "AnimState.getAnimNodes patched; " + states.size() + " states");
        if (!AnimMemoAgent.patched) return 1;

        Random rnd = new Random(42);
        long trials = 0, differ = 0;
        for (int round = 0; round < 200; round++) {
            for (StateCase sc : states) {
                // Only big states take the new path, so they get most of the tries
                for (int i = sc.state.nodes.size() >= 40 ? 50 : 1; i > 0; i--) {
                    long seed = rnd.nextLong();
                    List<AnimNode> off = pick(sc, seed, false), on = pick(sc, seed, true);
                    trials++;
                    if (!off.equals(on)) {
                        if (++differ <= 5) System.out.println("FAIL " + sc.name + ": stock " + names(off) + ", memo " + names(on));
                    }
                }
            }
        }
        System.out.println((differ == 0 ? "ok   " : "FAIL ") + trials + " node picks, " + differ + " differ; memo walks "
            + AnimConditionMemo.calls + ", nodes skipped " + AnimConditionMemo.skipped + ", self-checks "
            + AnimConditionMemo.checks.get() + ", mismatches " + AnimConditionMemo.mismatches.get());
        if (differ > 0 || AnimConditionMemo.mismatches.get() > 0) bad++;

        bad += timing(states);
        System.out.println(bad == 0 ? "PASS" : bad + " failed");
        return bad == 0 ? 0 : 1;
    }

    // Values chosen per variable from what its conditions test, so most nodes are near the edge of passing
    private static AnimationVariableSource source(StateCase sc, long seed) {
        return source(sc, seed, false);
    }

    // plain: a zombie Project A-Life doesn't run, so none of its variables are set
    private static AnimationVariableSource source(StateCase sc, long seed, boolean plain) {
        Random r = new Random(seed);
        AnimationVariableSource src = new AnimationVariableSource();
        for (Map.Entry<String, List<AnimCondition>> e : sc.vars.entrySet()) {
            String name = e.getKey();
            List<AnimCondition> cs = e.getValue();
            if (plain && name.toLowerCase().startsWith("alife")) continue;
            int roll = r.nextInt(10);
            if (roll == 0) continue; // missing
            AnimCondition c = cs.get(r.nextInt(cs.size()));
            switch (c.type) {
                case STRING, STRNEQ -> {
                    String v = r.nextInt(4) == 0 ? "other" : (r.nextBoolean() ? c.stringValue : c.stringValue.toUpperCase());
                    if (roll == 1) {
                        final String fv = v;
                        src.setVariable(name, () -> fv, null);
                    } else {
                        src.setVariable(name, v);
                    }
                }
                case BOOL -> {
                    boolean v = r.nextBoolean();
                    if (roll == 1) src.setVariable(name, () -> v, null);
                    else src.setVariable(name, v);
                }
                default -> {
                    float v = switch (r.nextInt(4)) {
                        case 0 -> c.floatValue;
                        case 1 -> c.floatValue + 0.5f;
                        case 2 -> c.floatValue - 0.5f;
                        default -> -c.floatValue;
                    };
                    if (roll == 1) {
                        final float fv = v;
                        src.setVariable(name, () -> fv, null);
                    } else {
                        src.setVariable(name, v);
                    }
                }
            }
        }
        return src;
    }

    private static List<AnimNode> pick(StateCase sc, long seed, boolean memo) {
        AnimConditionMemo.active = memo;
        List<AnimNode> out = new ArrayList<>();
        sc.state.getAnimNodes(source(sc, seed), out);
        return new ArrayList<>(out);
    }

    private static int timing(List<StateCase> states) {
        List<StateCase> zombie = new ArrayList<>();
        for (StateCase sc : states) if (sc.name.startsWith("zombie/") && sc.state.nodes.size() >= 40) zombie.add(sc);
        if (zombie.isEmpty()) {
            System.out.println("ok   no state is big enough for the guards, all of them stay stock");
            return 0;
        }
        for (boolean plain : new boolean[] {true, false}) {
            AnimationVariableSource[] srcs = new AnimationVariableSource[zombie.size()];
            for (int i = 0; i < srcs.length; i++) srcs[i] = source(zombie.get(i), i, plain);
            List<AnimNode> out = new ArrayList<>();
            double stock = 0, memo = 0;
            for (int rep = 0; rep < 3; rep++) {
                stock = time(zombie, srcs, out, false);
                memo = time(zombie, srcs, out, true);
            }
            System.out.printf("ok   %d big zombie states, %s: stock %.0f ns, memo %.0f ns per getAnimNodes (%.1fx)%n",
                zombie.size(), plain ? "ordinary zombie" : "random variables", stock, memo, stock / memo);
        }
        return 0;
    }

    private static double time(List<StateCase> states, AnimationVariableSource[] srcs, List<AnimNode> out, boolean memo) {
        AnimConditionMemo.active = memo;
        int n = states.size();
        long calls = 0, end = System.nanoTime() + 2_000_000_000L, start = System.nanoTime();
        while (System.nanoTime() < end) {
            for (int k = 0; k < 1000; k++) {
                int i = (int) (calls++ % n);
                states.get(i).state.getAnimNodes(srcs[i], out);
            }
        }
        return (System.nanoTime() - start) / (double) calls;
    }

    private static List<StateCase> load(String[] roots) {
        Map<String, StateCase> out = new LinkedHashMap<>();
        List<File> sets = new ArrayList<>();
        for (String root : roots) {
            File[] found = new File(root).listFiles(File::isDirectory);
            if (found != null) sets.addAll(List.of(found));
        }
        for (File set : sets) {
            File[] dirs = set.listFiles(File::isDirectory);
            if (dirs == null) continue;
            for (File dir : dirs) {
                StateCase sc = out.computeIfAbsent((set.getName() + "/" + dir.getName()).toLowerCase(), StateCase::new);
                List<File> files = new ArrayList<>();
                collect(dir, files);
                for (File f : files) {
                    AnimNode node;
                    try {
                        node = AnimNode.Parse(f.getPath());
                    } catch (Throwable t) {
                        continue;
                    }
                    if (node == null) continue;
                    sc.state.addNode(node);
                    for (AnimCondition c : node.conditions) {
                        if (c.type != AnimCondition.Type.OR && !c.name.isBlank()) sc.vars.computeIfAbsent(c.name, k -> new ArrayList<>()).add(c);
                    }
                }
            }
        }
        List<StateCase> filled = new ArrayList<>(out.values());
        filled.removeIf(sc -> sc.state.nodes.isEmpty());
        return filled;
    }

    private static void collect(File dir, List<File> out) {
        File[] fs = dir.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (f.isDirectory()) collect(f, out);
            else if (f.getName().endsWith(".xml")) out.add(f);
        }
    }

    private static String names(List<AnimNode> nodes) {
        StringBuilder sb = new StringBuilder("[");
        for (AnimNode n : nodes) sb.append(sb.length() > 1 ? ", " : "").append(n.name);
        return sb.append("]").toString();
    }
}
