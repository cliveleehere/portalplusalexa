package local.portal.listener;

import java.io.*;
import java.util.*;

/** Immutable, bounded, versioned examples. Only normalized spectral features are serialized. */
final class WakeProfile {
    private static final int MIN_FEEDBACK_FRAMES = 8; // 160 ms; enrollment still requires 300 ms.
    static final int LIMIT = 20;
    static final int FILTER_LIMIT = 100;
    final List<float[][]> positive, negative;
    // Unique creation times identify shared filters across saves. Legacy IDs are negative.
    final List<Long> added;

    WakeProfile() { this(Collections.emptyList(), Collections.emptyList(), Collections.emptyList()); }
    WakeProfile(List<float[][]> yes, List<float[][]> no, List<Long> times) {
        positive = Collections.unmodifiableList(yes);
        negative = Collections.unmodifiableList(no);
        added = Collections.unmodifiableList(times);
    }

    WakeProfile add(float[][] sample, boolean feedback) {
        List<float[][]> list = new ArrayList<>(feedback ? negative : positive);
        if (list.size() >= (feedback ? FILTER_LIMIT : LIMIT) || sample == null) return this;
        list.add(sample);
        if (!feedback) return new WakeProfile(list, negative, added);
        List<Long> times = new ArrayList<>(added);
        long now = System.currentTimeMillis();
        while (times.contains(now)) now++;
        times.add(now);
        return new WakeProfile(positive, list, times);
    }

    WakeProfile removeFilter(long id) {
        int index = added.indexOf(id);
        if (index < 0) return this;
        List<float[][]> samples = new ArrayList<>(negative);
        List<Long> times = new ArrayList<>(added);
        samples.remove(index);
        times.remove(index);
        return new WakeProfile(positive, samples, times);
    }

    WakeProfile undo(boolean feedback) {
        if (feedback) return added.isEmpty() ? this : removeFilter(added.get(added.size()-1));
        List<float[][]> list = new ArrayList<>(positive);
        if (list.isEmpty()) return this;
        list.remove(list.size() - 1);
        return new WakeProfile(list, negative, added);
    }

    String encode() {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        bytes.write(2);
        for (List<float[][]> group : Arrays.asList(positive, negative)) {
            bytes.write(group.size());
            for (float[][] sample : group) {
                bytes.write(sample.length);
                for (float[] row : sample)
                    for (float value : row) bytes.write(128 + Math.round(value * 127));
            }
        }
        for (long time : added)
            for (int shift = 56; shift >= 0; shift -= 8) bytes.write((int)(time >>> shift));
        return Base64.getEncoder().encodeToString(bytes.toByteArray());
    }

    static WakeProfile decode(String encoded) {
        if (encoded.isEmpty()) return new WakeProfile();
        ByteArrayInputStream in = new ByteArrayInputStream(Base64.getDecoder().decode(encoded));
        int version = in.read();
        if (version != 1 && version != 2) throw new IllegalArgumentException();
        List<float[][]> yes = new ArrayList<>(), no = new ArrayList<>();
        for (int group = 0; group < 2; group++) {
            int count = in.read();
            if (count < 0 || count > (group == 0 ? LIMIT : FILTER_LIMIT)) throw new IllegalArgumentException();
            for (int j = 0; j < count; j++) {
                int length = in.read();
                if (length < (group == 0 ? 15 : MIN_FEEDBACK_FRAMES) || length > 100) throw new IllegalArgumentException();
                float[][] sample = new float[length][SpeechLab.Keyword.BANDS];
                for (float[] row : sample) {
                    for (int k = 0; k < row.length; k++) {
                        int value = in.read();
                        if (value < 1) throw new IllegalArgumentException();
                        row[k] = (value - 128) / 127f;
                    }
                }
                (group == 0 ? yes : no).add(sample);
            }
        }
        if (in.available() != (version == 1 ? 0 : 8 * no.size())) throw new IllegalArgumentException();
        List<Long> times = new ArrayList<>();
        for (int i = 0; i < no.size(); i++) {
            long time = 0;
            if (version == 1) time = -1L - i;
            else for (int j = 0; j < 8; j++) time = (time << 8) | in.read();
            if (time == 0 || times.contains(time)) throw new IllegalArgumentException();
            times.add(time);
        }
        return new WakeProfile(yes, no, times);
    }

    // Compare only the timed "Alexa" portion, never the following command.
    static float[][] fingerprint(short[] recent, int buffered, long streamEnd, double start, double end) {
        if (!(start >= 0 && end > start && end - start <= 2)) return null;
        long offset = buffered - streamEnd;
        long from = Math.round(start * 16000) + offset;
        long to = Math.round(end * 16000) + offset;
        // A partial result may be short or start just before the retained audio.
        // Never extend past the recognized word to fill out a sample.
        from = Math.max(0, from);
        if (to > buffered || to - from < MIN_FEEDBACK_FRAMES * SpeechLab.BLOCK) return null;
        SpeechLab.Keyword word = new SpeechLab.Keyword();
        word.add(Arrays.copyOfRange(recent, (int)from, (int)to), (int)(to - from), -90);
        if (word.first < 0 || word.last - word.first + 1 < MIN_FEEDBACK_FRAMES) return null;
        return Arrays.copyOfRange(word.frames, word.first, word.last + 1);
    }

    // Keep the saved order intact for undo. Ties display newest first.
    static List<Integer> byLastBlock(long[] times) {
        List<Integer> order = new ArrayList<>(times.length);
        for (int i = times.length - 1; i >= 0; i--) order.add(i);
        order.sort((a, b) -> Long.compare(times[b], times[a]));
        return order;
    }

    boolean isDuplicate(float[][] sample) { return match(sample, .04) != 0; }
    boolean rejects(float[][] sample) { return match(sample, .16) != 0; }

    // Owned by the recording thread, never shared with the UI's immutable profile.
    static final class MatchOrder {
        final WakeProfile filters;
        private final int[][] byDuration = new int[151][];
        private final double[] norms;
        private int mostRecent = -1;
        private final double[] left = new double[151], right = new double[151];

        MatchOrder(WakeProfile filters, long[] times) {
            this.filters = filters;
            List<Integer> order = byLastBlock(times);
            norms = new double[order.size()];
            for (int i : order) norms[i] = maxNorm(filters.negative.get(i));
            int[] eligible = new int[order.size()];
            for (int length = 0; length < byDuration.length; length++) {
                int count = 0;
                for (int i : order) {
                    int n = filters.negative.get(i).length;
                    // Use the same inclusive bounds as the original matcher.
                    if (length >= n * .7 && length <= n * 1.5) eligible[count++] = i;
                }
                byDuration[length] = Arrays.copyOf(eligible, count);
            }
        }

        private static double maxNorm(float[][] sample) {
            double max = 0;
            for (float[] frame : sample) {
                double sum = 0;
                for (float v : frame) sum += (double)v * v;
                max = Math.max(max, sum);
            }
            return Math.sqrt(max);
        }

        long match(float[][] sample, boolean live) {
            if (sample == null || sample.length >= byDuration.length) return 0;
            int[] candidates = byDuration[sample.length];
            if (candidates.length == 0) return 0;
            double norm = maxNorm(sample);
            for (int index : candidates) {
                // Cauchy-Schwarz bounds dot products; allow for float multiplication rounding.
                double drop = Math.max(0, norm * norms[index] * 1.000001 - 1);
                if (SpeechLab.Keyword.distance(sample, sample.length, filters.negative.get(index),
                        left, right, .16, drop) < .16) {
                    if (live) promote(index);
                    return filters.added.get(index);
                }
            }
            return 0;
        }

        private void promote(int index) {
            if (index == mostRecent) return;
            mostRecent = index;
            // The next occurrence can have a different duration.
            for (int[] bucket : byDuration) {
                for (int i = 0; i < bucket.length; i++) {
                    if (bucket[i] != index) continue;
                    if (i > 0) {
                        System.arraycopy(bucket, 0, bucket, 1, i);
                        bucket[0] = index;
                    }
                    break;
                }
            }
        }
    }

    long match(float[][] sample, double threshold) {
        if (sample == null || negative.isEmpty()) return 0;
        SpeechLab.Keyword probe = new SpeechLab.Keyword();
        System.arraycopy(sample, 0, probe.frames, 0, sample.length);
        probe.size = sample.length;
        probe.first = 0;
        probe.last = sample.length - 1;
        for (int i = 0; i < negative.size(); i++)
            if (distance(probe, negative.get(i)) < threshold) return added.get(i);
        return 0;
    }

    private static double distance(SpeechLab.Keyword probe, float[][] ref) {
        if (probe.size > ref.length * 1.5) return 1;
        probe.best = Double.POSITIVE_INFINITY;
        probe.matches(ref);
        return probe.best;
    }
}
