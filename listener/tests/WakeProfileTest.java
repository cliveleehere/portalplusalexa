package local.portal.listener;

public final class WakeProfileTest {
    public static void main(String[] args) {
        short[] recent = new short[48000];
        for (int i=0; i<8; i++)
            System.arraycopy(SpeechLabTest.signal(i, false, 4000), 0, recent, 16000+i*1600, 1600);
        float[][] yes = WakeProfile.fingerprint(recent, 48000, 160000, 8, 8.8);
        for (int i=0; i<8; i++)
            System.arraycopy(SpeechLabTest.signal(i, true, 4000), 0, recent, 16000+i*1600, 1600);
        float[][] no = WakeProfile.fingerprint(recent, 48000, 160000, 8, 8.8);
        check(yes != null && no != null && yes.length == 40);
        check(WakeProfile.fingerprint(recent, 48000, 160000, 6, 7.2) == null);
        check(WakeProfile.fingerprint(recent, 48000, 160000, 9.5, 10.1) == null);
        // Short partial wakes are reportable, without including later command audio.
        float[][] brief = WakeProfile.fingerprint(recent, 48000, 160000, 8, 8.24);
        check(brief != null && brief.length == 12);
        WakeProfile feedback = WakeProfile.decode(new WakeProfile().add(brief, true).encode());
        check(feedback.rejects(brief));
        check(WakeProfile.fingerprint(recent, 48000, 160000, 8, 8.14) == null);
        check(WakeProfile.fingerprint(recent, 48000, 160000, 9, 9.4) == null);
        short[] clipped = java.util.Arrays.copyOfRange(recent, 16000, 48000);
        check(WakeProfile.fingerprint(clipped, 32000, 160000, 7.9, 8.24).length == 12);
        WakeProfile p = new WakeProfile().add(yes, false).add(no, true);
        VoiceBank bank = VoiceBank.decode(p.encode());
        check(!bank.ready() && bank.feedback.rejects(no) && !bank.feedback.rejects(yes));
        check(bank.people.get(0).examples.negative.isEmpty());
        bank = bank.update(1, "Test: 你好", true, new WakeProfile().add(yes, false));
        check(!bank.ready() && run(bank, -1, false) == null); // never pool two people's samples
        bank = bank.examples(1, bank.people.get(1).examples.add(yes, false));
        bank = VoiceBank.decode(bank.encode());
        check(bank.ready() && bank.people.get(1).name.equals("Test: 你好"));
        check(run(bank, 0, false) == null);
        float[][] hit = run(bank, 1, false);
        check(hit != null && hit.length >= 10 && hit.length <= 100);
        check(run(bank, -1, false) != null);
        check(run(bank.feedback(new WakeProfile()), -1, true) == null);
        check(run(bank.feedback(bank.feedback.add(hit, true)), -1, false) == null);
        check(run(bank.update(1, "Renamed", false, bank.people.get(1).examples), -1, false) == null);
        check(!bank.remove(1).ready() && bank.remove(1).feedback.rejects(no));
        check(!bank.examples(1, bank.people.get(1).examples.undo(false)).ready());
        try { bank.update(1, "household", true, p); throw new AssertionError("duplicate name"); }
        catch (IllegalArgumentException expected) { }
        for (int i=0; i<30; i++) p = p.add(yes,false).add(no,true);
        check(p.positive.size()==20 && p.negative.size()==20);
        try { WakeProfile.decode("AQEF"); throw new AssertionError("truncated profile"); }
        catch (IllegalArgumentException expected) { }
        System.out.println("Voice profiles: migration, streaming, isolation, feedback, undo and limits passed");
    }

    static float[][] run(VoiceBank bank, int only, boolean alternate) {
        PersonalDetector detector = new PersonalDetector(bank, only);
        short[] silence = new short[1600];
        for (int i=0; i<70; i++) check(detector.feed(silence, 1600, -60) == null);
        for (int i=0; i<12; i++) {
            short[] pcm = i < 8 ? SpeechLabTest.signal(i, alternate, 1800) : silence;
            float[][] match = detector.feed(pcm, 1600, -60);
            if (match != null) {
                check(detector.tail >= 0 && detector.tail <= 3200);
                return match;
            }
        }
        return null;
    }

    static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }
}
