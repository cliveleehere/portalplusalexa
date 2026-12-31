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

    public static void main(String[] args) {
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
