package local.portal.listener;

import java.util.Arrays;
import java.util.Locale;

/** Audio-thread analysis for mono 16 kHz PCM. No file or network access. */
final class SpeechLab {
    static final int BLOCK = 320; // 20 ms

    // Provisional words replace, rather than append to, the previous partial result.
    static String caption(String committed, String partial) {
        if (committed.isEmpty()) return partial.replaceFirst("^(?:hey )?alexa(?: +|$)", "");
        return partial.isEmpty() ? committed : committed + " " + partial;
    }
    // Streaming spectral attenuation. Two half-overlapping sine windows reconstruct
    // unity gain; staging one frame adds 16 ms regardless of AudioRecord read size.
    static final class Suppressor {
        static final String[] LEVELS = {"Off", "Low", "Medium", "High"};
        private static final int N = 256, H = N / 2;
        private static final double[] MIN_GAIN = {1, .56, .32, .16};
        private final double[] input = new double[N], window = new double[N];
        private final double[] re = new double[N], im = new double[N];
        private final double[] next = new double[H], overlap = new double[H];
        private final double[] cos = new double[H], sin = new double[H];
        private final double[] power = new double[H+1], noise = new double[H+1], gain = new double[H+1];
        private final double[][] minima = new double[5][H+1];
        private int pos, frames, bucket;
        final int level;

        Suppressor(int level) {
            this.level = level;
            for (int i = 0; i < N; i++) window[i] = Math.sin(Math.PI * (i + .5) / N);
            for (int i = 0; i < H; i++) {
                cos[i] = Math.cos(2*Math.PI*i/N);
                sin[i] = Math.sin(2*Math.PI*i/N);
            }
            Arrays.fill(gain, 1);
            for (double[] row : minima) Arrays.fill(row, Double.POSITIVE_INFINITY);
        }

        void process(short[] samples, int count, boolean learn) {
            if (level == 0) return;
            for (int i = 0; i < count; i++) {
                input[H+pos] = samples[i];
                samples[i] = (short)Math.round(Math.max(-32768, Math.min(32767, next[pos])));
                if (++pos == H) {
                    frame(learn);
                    pos = 0;
                }
            }
        }

        private void frame(boolean learn) {
            for (int i = 0; i < N; i++) re[i] = input[i] * window[i];
            System.arraycopy(input, H, input, 0, H);
            Arrays.fill(im, 0);
            fft(false);
            // Minimum smoothed power across five 400 ms intervals rejects short
            // foreground sounds. Allow a warm-up before attenuating anything.
            for (int k = 0; k <= H; k++) {
                double p = re[k]*re[k] + im[k]*im[k];
                power[k] += (frames == 0 ? 1 : .18) * (p - power[k]);
                if (learn && frames >= 10) {
                    minima[bucket][k] = Math.min(minima[bucket][k], power[k]);
                    double floor = minima[bucket][k];
                    for (double[] row : minima) floor = Math.min(floor, row[k]);
                    noise[k] = floor;
                }
                double target = frames < 50 ? 1 : Math.max(MIN_GAIN[level],
                        1 - (1 + .25*level)*noise[k] / (1 + power[k]));
                // Open quickly for speech, close slowly to avoid flutter.
                gain[k] += (target > gain[k] ? .8 : .12) * (target - gain[k]);
                re[k] *= gain[k];
                im[k] *= gain[k];
                if (k > 0 && k < H) {
                    re[N-k] = re[k];
                    im[N-k] = -im[k];
                }
            }
            if (learn && ++frames % 50 == 0) {
                bucket = (bucket + 1) % minima.length;
                Arrays.fill(minima[bucket], Double.POSITIVE_INFINITY);
            }
            fft(true);
            for (int i = 0; i < H; i++) {
                next[i] = overlap[i] + re[i]*window[i]/N;
                overlap[i] = re[H+i]*window[H+i]/N;
            }
        }

        // In-place radix-2 transform, with inverse scaling folded into synthesis.
        private void fft(boolean inverse) {
            for (int i = 0; i < N; i++) {
                int j = Integer.reverse(i) >>> 24;
                if (i >= j) continue;
                double t = re[i]; re[i] = re[j]; re[j] = t;
                t = im[i]; im[i] = im[j]; im[j] = t;
            }
            for (int size = 2; size <= N; size *= 2) {
                for (int start = 0; start < N; start += size) {
                    for (int j = 0; j < size/2; j++) {
                        int a = start+j, b = a+size/2, k = j*N/size;
                        double c = cos[k], s = inverse ? sin[k] : -sin[k];
                        double x = c*re[b] - s*im[b], y = s*re[b] + c*im[b];
                        re[b] = re[a]-x; im[b] = im[a]-y;
                        re[a] += x; im[a] += y;
                    }
                }
            }
        }
    }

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
            best = Math.min(best, distance(frames, size, ref, left, right, Double.POSITIVE_INFINITY, 0));
            return best <= LIMIT;
        }

        static double distance(float[][] frames, int size, float[][] ref, double[] prev, double[] next,
                               double threshold, double maxDrop) {
            Arrays.fill(prev, 0);
            int remaining = ref.length;
            for (float[] target : ref) {
                next[0] = Double.POSITIVE_INFINITY;
                double minimum = Double.POSITIVE_INFINITY;
                for (int j = 1; j <= size; j++) {
                    double dot = 0;
                    for (int k = 0; k < BANDS; k++) dot += target[k] * frames[j-1][k];
                    next[j] = 1 - dot + Math.min(prev[j-1], .12 + Math.min(prev[j], next[j-1]));
                    if (next[j] < minimum) minimum = next[j];
                }
                // Quantization can make 1-dot negative. When maxDrop <= the horizontal
                // penalty, extra horizontal steps cannot further reduce a row minimum.
                remaining--;
                if (maxDrop <= .12 && minimum > threshold * ref.length + remaining * maxDrop + 1e-9)
                    return Double.POSITIVE_INFINITY;
                double[] tmp = prev; prev = next; next = tmp;
            }
            double best = Double.POSITIVE_INFINITY;
            for (int j = 1; j <= size; j++) best = Math.min(best, prev[j]);
            return best / ref.length;
        }
    }

    // Per-stream evidence. Vosk confidence and DTW distance are not probabilities
    // on a common scale. Adjust their gates, never average the two raw numbers.
    static final class Weighted {
        final int personalPercent, sensitivity;
        final double voskGate, personalGate;
        private long now, voskAt = -16000, personalAt = -16000, voskEnd, personalEnd;
        private double confidence, distance;
        boolean agreement;

        Weighted(int personalPercent, int sensitivity) {
            this.personalPercent = personalPercent;
            this.sensitivity = sensitivity;
            int bias = personalPercent - 50;
            voskGate = (sensitivity + 2 + .2 * bias) / 100;
            personalGate = .242 + .0008 * bias;
        }

        void advance(int samples) { now += samples; }
        double candidateLimit() { return personalGate + .032; }
        boolean candidate(double score) { return score >= voskGate - .08; }

        private boolean aligned() {
            // Require both recent observations and nearby acoustic endpoints.
            return now - voskAt <= 8000 && now - personalAt <= 8000
                    && Math.abs(voskEnd - personalEnd) <= 6400;
        }

        boolean vosk(double score, int tail) {
            agreement = false;
            if (!candidate(score)) return false;
            confidence = score;
            voskEnd = now - tail;
            voskAt = tail < 0 ? -16000 : now;
            agreement = aligned();
            return score >= voskGate || agreement;
        }

        boolean personal(double cost, int tail) {
            agreement = false;
            if (!(cost < candidateLimit())) return false;
            distance = cost;
            personalEnd = now - tail;
            personalAt = now;
            agreement = aligned();
            return cost < personalGate || agreement;
        }

        String describe(boolean fromVosk, boolean accepted) {
            String v = fromVosk || agreement ? Math.round(confidence * 100) + "%" : "—";
            String p = !fromVosk || agreement ? String.format(Locale.US, "%.3f", distance) : "—";
            return (100-personalPercent) + "/" + personalPercent + " · Vosk " + v
                    + " · Personal distance " + p + " · "
                    + (agreement ? "agreement" : accepted ? "solo" : "needs agreement");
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

