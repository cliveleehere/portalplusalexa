package local.portal.listener;

import java.util.*;

/** Streaming subsequence DTW. One column per reference, no growing audio history. */
final class PersonalDetector {
    static final double LIMIT = .25;
    private static final class Track {
        final float[][] reference;
        final double[] costs;
        final int[] lengths;
        Track(float[][] ref) {
            reference = ref;
            costs = new double[ref.length+1];
            lengths = new int[costs.length];
            Arrays.fill(costs, Double.POSITIVE_INFINITY);
            costs[0] = 0;
        }

        double advance(float[] frame) {
            double diagonal = 0;
            int duration = 0;
            for (int i = 1; i < costs.length; i++) {
                double previous = costs[i];
                int length = lengths[i];
                double best = diagonal;
                int span = duration + 1;
                if (previous + .12 < best) {
                    best = previous + .12;
                    span = length + 1;
                }
                if (costs[i-1] + .12 < best) {
                    best = costs[i-1] + .12;
                    span = lengths[i-1];
                }
                float[] target = reference[i-1];
                double dot = 0;
                for (int k = 0; k < frame.length; k++) dot += frame[k]*target[k];
                costs[i] = best + 1 - dot;
                lengths[i] = span;
                diagonal = previous;
                duration = length;
            }
            int n = reference.length, size = lengths[n];
            return size >= Math.max(10, n*.7) && size <= Math.min(100, n*1.5) ? costs[n]/n : 1;
        }
    }

    final VoiceBank bank;
    private final Map<String, Track[]> groups = new LinkedHashMap<>();
    private final SpeechLab.Keyword chunk = new SpeechLab.Keyword();
    private final float[][] history = new float[110][SpeechLab.Keyword.BANDS];
    private final boolean[] active = new boolean[history.length];
    private int cursor, pending, length, delay, cooldown;
    private final SpeechLab.Weighted weighted;
    private final double limit;
    private double best;
    int tail;
    String matchedProfile;

    private final java.util.function.Predicate<float[][]> blocked;

    PersonalDetector(VoiceBank bank, int only) {
        this(bank, only, bank.feedback::rejects);
    }

    PersonalDetector(VoiceBank bank, int only, java.util.function.Predicate<float[][]> blocked) {
        this(bank, only, blocked, null);
    }

    PersonalDetector(VoiceBank bank, int only, java.util.function.Predicate<float[][]> blocked,
                     SpeechLab.Weighted weighted) {
        this.weighted = weighted;
        best = limit = weighted == null ? LIMIT : weighted.candidateLimit();
        this.blocked = blocked;
        this.bank = bank;
        for (int i = 0; i < bank.people.size(); i++) {
            VoiceBank.Person p = bank.people.get(i);
            if (!p.ready() || (only >= 0 && only != i)) continue;
            Track[] group = new Track[p.examples.positive.size()];
            for (int j = 0; j < group.length; j++) group[j] = new Track(p.examples.positive.get(j));
            groups.put(p.name, group);
        }
    }

    float[][] feed(short[] pcm, int count, double floor) {
        chunk.size = 0;
        chunk.first = chunk.last = -1;
        chunk.add(pcm, count, floor);
        for (int f = 0; f < chunk.size; f++) {
            float[] frame = chunk.frames[f];
            System.arraycopy(frame, 0, history[cursor], 0, frame.length);
            active[cursor] = SpeechLab.level(pcm, f * SpeechLab.BLOCK) > Math.max(-62, floor + 7);
            cursor = (cursor + 1) % history.length;
            if (cooldown > 0) cooldown--;
            if (pending > 0) delay++;
            for (Map.Entry<String, Track[]> group : groups.entrySet()) {
                double first = 1, second = 1;
                int span = 0;
                for (Track track : group.getValue()) {
                    double score = track.advance(frame);
                    if (score < first) {
                        second = first;
                        first = score;
                        span = track.lengths[track.reference.length];
                    } else if (score < second) second = score;
                }
                if (cooldown != 0 || second >= best) continue;
                int loud = 0;
                for (int i = 1; i <= span; i++)
                    if (active[(cursor + history.length - i) % history.length]) loud++;
                if (loud < span / 2) continue;
                best = second;
                matchedProfile = group.getKey();
                length = span;
                delay = 0;
                if (pending == 0) pending = 6;
            }
            // Let the cost reach a local minimum; replay everything after that endpoint.
            if (pending > 0 && --pending == 0) {
                float[][] sample = new float[length][];
                for (int i = 0; i < length; i++)
                    sample[i] = history[(cursor + history.length - delay - length + i) % history.length].clone();
                double cost = best;
                best = limit;
                if (blocked.test(sample)) {
                    cooldown = 20;
                    continue;
                }
                tail = count - (f + 1 - delay) * SpeechLab.BLOCK;
                if (weighted != null && !weighted.personal(cost, tail)) continue;
                return sample;
            }
        }
        return null;
    }
}
