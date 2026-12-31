package local.portal.listener;

import java.io.*;
import java.util.*;

/** Immutable, bounded, versioned examples. Only normalized spectral features are serialized. */
final class WakeProfile {
    private static final int MIN_FEEDBACK_FRAMES = 8; // 160 ms; enrollment still requires 300 ms.
    static final int LIMIT = 20;
    final List<float[][]> positive, negative;

    WakeProfile() { this(Collections.emptyList(), Collections.emptyList()); }
    WakeProfile(List<float[][]> yes, List<float[][]> no) {
        positive = Collections.unmodifiableList(yes);
        negative = Collections.unmodifiableList(no);
    }

    WakeProfile add(float[][] sample, boolean feedback) {
        List<float[][]> list = new ArrayList<>(feedback ? negative : positive);
        if (list.size() >= LIMIT || sample == null) return this;
        list.add(sample);
        return feedback ? new WakeProfile(positive, list) : new WakeProfile(list, negative);
    }

    WakeProfile undo(boolean feedback) {
        List<float[][]> list = new ArrayList<>(feedback ? negative : positive);
        if (list.isEmpty()) return this;
        list.remove(list.size() - 1);
        return feedback ? new WakeProfile(positive, list) : new WakeProfile(list, negative);
    }

    String encode() {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        bytes.write(1);
        for (List<float[][]> group : Arrays.asList(positive, negative)) {
            bytes.write(group.size());
            for (float[][] sample : group) {
                bytes.write(sample.length);
                for (float[] row : sample)
                    for (float value : row) bytes.write(128 + Math.round(value * 127));
            }
        }
        return Base64.getEncoder().encodeToString(bytes.toByteArray());
    }

    static WakeProfile decode(String encoded) {
        if (encoded.isEmpty()) return new WakeProfile();
        ByteArrayInputStream in = new ByteArrayInputStream(Base64.getDecoder().decode(encoded));
        if (in.read() != 1) throw new IllegalArgumentException();
        WakeProfile profile = new WakeProfile();
        for (int group = 0; group < 2; group++) {
            int count = in.read();
            if (count < 0 || count > LIMIT) throw new IllegalArgumentException();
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
                profile = profile.add(sample, group != 0);
            }
        }
        if (in.available() != 0) throw new IllegalArgumentException();
        return profile;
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

    boolean rejects(float[][] sample) {
        if (sample == null || negative.isEmpty()) return false;
        SpeechLab.Keyword probe = new SpeechLab.Keyword();
        System.arraycopy(sample, 0, probe.frames, 0, sample.length);
        probe.size = sample.length;
        probe.first = 0;
        probe.last = sample.length - 1;
        for (float[][] ref : negative) if (distance(probe, ref) < .16) return true;
        return false;
    }

    private static double distance(SpeechLab.Keyword probe, float[][] ref) {
        if (probe.size > ref.length * 1.5) return 1;
        probe.best = Double.POSITIVE_INFINITY;
        probe.matches(ref);
        return probe.best;
    }
}
