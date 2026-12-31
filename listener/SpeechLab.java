package local.portal.listener;

import java.util.Arrays;
import java.util.Locale;

/** Audio-thread analysis for mono 16 kHz PCM. No file or network access. */
final class SpeechLab {
    static final int BLOCK = 320; // 20 ms
    static final class Voice {
        double floor = -60;
        private int run, hold;
        private final double[] quiet = new double[100];
        private final double[] sorted = new double[quiet.length];
        private int index, filled;

        void clearSpeech() { run = hold = 0; }

        // Track the lower fifth of the last two seconds of idle input, not peak speech.
        boolean process(short[] pcm, int count, boolean idle) {
            for (int p = 0; p + BLOCK <= count; p += BLOCK) {
                double db = level(pcm, p);
                if (idle && db > -89) {
                    quiet[index] = db;
                    index = (index + 1) % quiet.length;
                    filled = Math.min(filled + 1, quiet.length);
                    if (index % 10 == 0) {
                        System.arraycopy(quiet, 0, sorted, 0, filled);
                        Arrays.sort(sorted, 0, filled);
                        floor = Math.min(-30, sorted[filled / 5]);
                    }
                }
                if (idle) continue;
                boolean likely = db > Math.max(-62, floor + 7) && speechBand(pcm, p);
                run = likely ? run + 1 : 0;
                if (run >= 3) hold = 12;
                else if (hold > 0) hold--;
            }
            return hold > 0;
        }

        // Reject DC, rumble, hiss and near-pure tones. Require some pitch correlation.
        private static boolean speechBand(short[] pcm, int p) {
            int crossings = 0;
            for (int i = 1; i < BLOCK; i++)
                if ((pcm[p+i] < 0) != (pcm[p+i-1] < 0)) crossings++;
            if (crossings < 3 || crossings > 120) return false;
            double best = 0;
            for (int lag = 40; lag <= 200; lag += 2) {
                double ab = 0, aa = 1, bb = 1;
                for (int i = lag; i < BLOCK; i += 2) {
                    double a = pcm[p+i], b = pcm[p+i-lag];
                    ab += a*b; aa += a*a; bb += b*b;
                }
                best = Math.max(best, ab / Math.sqrt(aa*bb));
            }
            return best > .42 && best < .997;
        }
    }

    static double level(short[] pcm, int p) {
        double sum = 0;
        for (int i = p; i < p + BLOCK; i++) sum += pcm[i] * pcm[i];
        return 10 * Math.log10(Math.max(1, sum / BLOCK) / 1073741824.0);
    }

    // Experimental speaker-specific keyword spotter. Compare sequences of normalized
    // log spectral bands, allowing local differences in pronunciation speed (DTW).
    static final class Keyword {
        static final int BANDS = 14;
        static final double LIMIT = .32;
        final float[][] frames = new float[150][BANDS];
        final double[] left = new double[151], right = new double[151];
        int size, first = -1, last = -1;
        double best = Double.POSITIVE_INFINITY;
        private final double[] coeff = new double[BANDS * 3];
        private final double[] window = new double[BLOCK];

        Keyword() {
            for (int i = 0; i < coeff.length; i++)
                coeff[i] = 2 * Math.cos(2 * Math.PI * 160 * Math.pow(30, i / 41.0) / 16000);
            for (int i = 0; i < BLOCK; i++) window[i] = .5 - .5 * Math.cos(2*Math.PI*i/(BLOCK-1));
        }

        void add(short[] pcm, int count, double floor) {
            for (int p = 0; p + BLOCK <= count && size < frames.length; p += BLOCK) {
                if (level(pcm, p) > Math.max(-62, floor + 7)) {
                    if (first < 0) first = size;
                    last = size;
                }
                float[] out = frames[size++];
                double mean = 0;
                for (int b = 0; b < BANDS; b++) {
                    double power = 1;
                    for (int k = 0; k < 3; k++) {
                        double c = coeff[3*b+k], a = 0, z = 0;
                        for (int i = 0; i < BLOCK; i++) {
                            double v = window[i] * pcm[p+i] + c*a - z;
                            z = a; a = v;
                        }
                        power += a*a + z*z - c*a*z;
                    }
                    out[b] = (float)Math.log(power);
                    mean += out[b] / BANDS;
                }
                double norm = 1e-6;
                for (int b = 0; b < BANDS; b++) {
                    out[b] -= mean;
                    norm += out[b] * out[b];
                }
                double scale = 1 / Math.sqrt(norm);
                for (int b = 0; b < BANDS; b++) out[b] *= scale;
            }
        }

        float[][] template() {
            int length = last - first + 1;
            if (first < 0 || length < 15 || length > 100) return null;
            return Arrays.copyOfRange(frames, first, last + 1);
        }

        boolean matches(float[][] ref) {
            if (ref == null || last < 0 || last - first + 1 < ref.length * .7) return false;
            double[] prev = left, next = right;
            Arrays.fill(prev, 0);
            for (float[] target : ref) {
                next[0] = Double.POSITIVE_INFINITY;
                for (int j = 1; j <= size; j++) {
                    double dot = 0;
                    for (int k = 0; k < BANDS; k++) dot += target[k] * frames[j-1][k];
                    next[j] = 1 - dot + Math.min(prev[j-1], .12 + Math.min(prev[j], next[j-1]));
                }
                double[] tmp = prev; prev = next; next = tmp;
            }
            for (int j = 1; j <= size; j++) best = Math.min(best, prev[j] / ref.length);
            return best <= LIMIT;
        }
    }

    static final class Score {
        int positives, negatives, misses, falseWakes, hits;
        long latency, cpu;
        void add(boolean positive, int detectedMs, long cpuNs) {
            if (positive) {
                positives++;
                if (detectedMs < 0) misses++;
                else { hits++; latency += detectedMs; }
            } else {
                negatives++;
                if (detectedMs >= 0) falseWakes++;
            }
            cpu += cpuNs;
        }
        String report(String name) {
            return String.format(Locale.US, "%s: %d/%d missed · %d/%d false · %s · %.1f ms CPU/trial",
                    name, misses, positives, falseWakes, negatives,
                    hits == 0 ? "no hits" : latency/hits + " ms to hit",
                    cpu / 1e6 / Math.max(1, positives + negatives));
        }
    }
}

