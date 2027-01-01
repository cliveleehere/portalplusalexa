package local.portal.listener;

import java.util.Random;

public class SpeechLabTest {
    static void check(boolean pass, String message) {
        if (!pass) throw new AssertionError(message);
    }

    static short[] signal(int frame, boolean alternate, int gain) {
        short[] samples = new short[1600];
        Random random = new Random(frame + gain);
        for (int i = 0; i < samples.length; i++) {
            double t = (frame * 1600 + i) / 16000.0;
            double pitch = alternate ? 270 : 130 + 5 * frame;
            double phase = 2 * Math.PI * pitch * t;
            double value = Math.sin(phase) + .6 * Math.sin(phase * (alternate ? 8 : 3))
                    + .3 * Math.sin(phase * (alternate ? 10 : 6)) + .13 * random.nextGaussian();
            samples[i] = (short)(gain * value);
        }
        return samples;
    }

    static void suppression() {
        double previous = 1;
        for (int level = 0; level <= 3; level++) {
            SpeechLab.Suppressor filter = new SpeechLab.Suppressor(level);
            Random rng = new Random(31);
            short[] raw = new short[80000];
            for (int i = 0; i < raw.length; i++)
                raw[i] = (short)(200*rng.nextGaussian() + 500*Math.sin(i*Math.PI/64)
                        + (i >= 64000 ? 3000*Math.sin(i*Math.PI/8) : 0));
            short[] out = raw.clone();
            filter.process(out, 64000, true);
            check(out[64000] == raw[64000], "partial read boundary");
            short[] command = java.util.Arrays.copyOfRange(raw, 64000, raw.length);
            filter.process(command, command.length, false);
            if (level == 0) {
                check(java.util.Arrays.equals(raw, out), "off bypass");
                continue;
            }
            for (int i = 256; i < 6000; i++) check(out[i] == raw[i-256], "warm-up reconstruction");
            double before = 0, after = 0, tone = 0;
            for (int i = 48000; i < 64000; i++) {
                before += raw[i]*raw[i];
                after += out[i]*out[i];
            }
            for (int i = 1600; i < command.length; i++) tone += command[i]*Math.sin(i*Math.PI/8);
            check(tone / 7200 > 2700, "preserve foreground during capture");
            double ratio = Math.sqrt(after/before);
            check(ratio < previous - .05, "stronger suppression");
            System.out.println(SpeechLab.Suppressor.LEVELS[level] + " synthetic noise dB: " + 20*Math.log10(ratio));
            previous = ratio;
        }
    }

    static void weighted() {
        SpeechLab.Weighted standard = new SpeechLab.Weighted(20, 75);
        SpeechLab.Weighted personal = new SpeechLab.Weighted(80, 75);
        check(standard.vosk(.75, 0) && !personal.vosk(.75, 0), "favor Vosk");
        standard.advance(9000);
        personal.advance(9000);
        check(!standard.personal(.24, 0) && personal.personal(.24, 0), "favor Personal");
        SpeechLab.Weighted w = new SpeechLab.Weighted(60, 75);
        check(!w.vosk(.74, 3200) && !w.vosk(.74, 3200), "same detector cannot corroborate");
        w.advance(1600);
        check(w.personal(.27, 2400) && w.agreement, "Vosk then Personal");
        w = new SpeechLab.Weighted(60, 75);
        check(!w.personal(.26, 1600), "borderline profile");
        w.advance(6400);
        check(w.vosk(.73, 8000) && w.agreement, "Personal then delayed Vosk");
        w.advance(8001);
        check(!w.vosk(.73, 16001), "expired evidence");
        check(!w.personal(.26, 0), "different acoustic endpoints");
        check(!w.vosk(.73, -1), "missing timing cannot corroborate");
        check(w.vosk(.95, -1) && !w.agreement, "strong solo Vosk");
        w = new SpeechLab.Weighted(60, 75);
        check(!w.vosk(.5, 0) && !w.personal(.26, 0), "weak evidence cannot corroborate");
        check(w.personal(.1, 0) && !w.agreement, "strong solo profile");
        check(new SpeechLab.Weighted(60, 65).vosk(.70, 0), "respect sensitivity");
        System.out.println("Weighted gates, agreement, expiry, timing and sensitivity passed");
    }

    public static void main(String[] args) {
        weighted();
        check(SpeechLab.caption("", "hey alexa turn").equals("turn"), "hide wake prefix");
        check(SpeechLab.caption("", "alexa").isEmpty(), "wake only");
        check(SpeechLab.caption("", "alexander").equals("alexander"), "whole words only");
        check(SpeechLab.caption("turn on", "the light").equals("turn on the light"), "continued partial");
        check(SpeechLab.caption("turn on", "").equals("turn on"), "partial retracted");
        suppression();
        SpeechLab.Voice voice = new SpeechLab.Voice();
        short[] quiet = new short[1600];
        Random r = new Random(24);
        for (int i = 0; i < quiet.length; i++) quiet[i] = (short)(r.nextGaussian()*30);
        for (int i = 0; i < 30; i++) voice.process(quiet, 1600, true);
        check(voice.floor < -58 && voice.floor > -64, "noise estimate");
        check(!voice.process(quiet, 1600, false), "ambient noise");
        short[] tone = new short[1600];
        for (int i = 0; i < tone.length; i++) tone[i] = (short)(10000*Math.sin(2*Math.PI*500*i/16000));
        check(!voice.process(tone, 1600, false), "pure tone");
        check(voice.process(signal(2, false, 5000), 1600, false), "voiced input");
        check(voice.process(quiet, 1600, false), "short gap");
        for (int i=0;i<4;i++) voice.process(quiet,1600,false);
        check(!voice.process(quiet,1600,false), "release");
        SpeechLab.Keyword train = new SpeechLab.Keyword(), positive = new SpeechLab.Keyword(),
                control = new SpeechLab.Keyword(), noise = new SpeechLab.Keyword();
        for (int i = 0; i < 30; i++) {
            train.add(i < 8 ? signal(i,false,4000) : quiet, 1600, -60);
            positive.add(i >= 6 && i < 14 ? signal(i-6,false,1800) : quiet, 1600, -60);
            control.add(i < 8 ? signal(i,true,4000) : quiet, 1600, -60);
            noise.add(quiet, 1600, -60);
        }
        float[][] ref = train.template();
        check(ref != null && noise.template() == null, "template validation");
        check(positive.matches(ref), "matching shape at lower level");
        check(!control.matches(ref) && !noise.matches(ref), "other spectrum and noise");
        SpeechLab.Score score = new SpeechLab.Score();
        score.add(true,700,1000000);
        score.add(true,-1,2000000);
        score.add(false,800,1000000);
        score.add(false,-1,2000000);
        check(score.report("Test").contains("1/2 missed · 1/2 false · 700 ms to hit · 1.5 ms CPU/trial"), "scoring");
        System.out.println("SpeechLab checks passed; synthetic distances: match=" + positive.best + ", control=" + control.best);
    }
}
