package local.portal.listener;

public final class WakeProfileTest {
    static float[][] constant(int n, float value) {
        float[][] frames = new float[n][SpeechLab.Keyword.BANDS];
        for (float[] frame : frames) frame[0] = value;
        return frames;
    }

    static void checkOptimization() {
        // A row can exceed the cutoff before later, slightly negative costs recover.
        float[][] ref = constant(40, 1.01f);
        for (int i=0; i<7; i++) ref[i][0] = .06f;
        WakeProfile profile = new WakeProfile().add(ref, true);
        WakeProfile.MatchOrder scan = new WakeProfile.MatchOrder(profile, new long[1]);
        check(scan.match(constant(40, 1), false) != 0);
        check(scan.match(constant(27, 1), false) == 0);
        check(scan.match(constant(60, 1), false) != 0);
        check(scan.match(constant(61, 1), false) == 0);
        // A short match should also promote the winner for longer probes.
        profile = new WakeProfile().add(constant(20, 1), true).add(constant(30, 1), true);
        scan = new WakeProfile.MatchOrder(profile, new long[]{0, 1});
        check(scan.match(constant(20, 1), false) == profile.added.get(0));
        check(scan.match(constant(30, 1), false) == profile.added.get(1));
        check(scan.match(constant(20, 1), true) == profile.added.get(0));
        check(scan.match(constant(30, 1), false) == profile.added.get(0));
        java.util.Random rng = new java.util.Random(34);
        for (int trial=0; trial<100; trial++) {
            WakeProfile filters = new WakeProfile();
            long[] times = new long[8];
            for (int i=0; i<times.length; i++) {
                times[i] = times.length-i;
                float[][] frames = constant(8+rng.nextInt(93), 0);
                for (float[] frame : frames) {
                    double angle = rng.nextDouble()*1.6;
                    frame[0] = (float)Math.cos(angle);
                    frame[1] = (float)Math.sin(angle);
                }
                filters = filters.add(frames, true);
            }
            filters = WakeProfile.decode(filters.encode());
            scan = new WakeProfile.MatchOrder(filters, times);
            for (int i=0; i<10; i++) {
                float[][] sample = constant(8+rng.nextInt(93), 0);
                for (float[] frame : sample) {
                    double angle = rng.nextDouble()*3;
                    frame[0] = (float)Math.cos(angle);
                    frame[1] = (float)Math.sin(angle);
                }
                check(scan.match(sample, false) == filters.match(sample, .16));
            }
        }
        System.out.println("Duration boundaries, promotion, negative costs and 1000 reference comparisons passed");
    }

    public static void main(String[] args) {
        checkOptimization();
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
        check(run(bank, -1, false, new SpeechLab.Weighted(60, 75)) != null);
        check(run(bank.feedback(bank.feedback.add(hit, true)), -1, false,
                new SpeechLab.Weighted(60, 75)) == null);
        check(run(bank.update(1, "Renamed", false, bank.people.get(1).examples), -1, false) == null);
        check(!bank.remove(1).ready() && bank.remove(1).feedback.rejects(no));
        check(!bank.examples(1, bank.people.get(1).examples.undo(false)).ready());
        try { bank.update(1, "household", true, p); throw new AssertionError("duplicate name"); }
        catch (IllegalArgumentException expected) { }
        // Legacy v1 stored samples without dates. Preserve them without inventing times.
        byte[] legacy = java.util.Base64.getDecoder().decode(p.encode());
        legacy[0] = 1;
        WakeProfile old = WakeProfile.decode(java.util.Base64.getEncoder().encodeToString(
                java.util.Arrays.copyOf(legacy, legacy.length-8)));
        check(old.added.get(0) == -1 && old.match(no, .16) == -1);
        WakeProfile mixed = old.add(yes, true).add(brief, true);
        long id = mixed.added.get(1);
        mixed = WakeProfile.decode(mixed.encode());
        check(id > 0 && mixed.match(yes, .04) == id);
        check(mixed.isDuplicate(yes) && !old.isDuplicate(yes));
        check(WakeProfile.byLastBlock(new long[]{200, 0, 300, 100, 0})
                .equals(java.util.Arrays.asList(2, 0, 3, 4, 1)));
        check(WakeProfile.byLastBlock(new long[]{0, 0}).equals(java.util.Arrays.asList(1, 0)));
        check(WakeProfile.byLastBlock(new long[0]).isEmpty());
        WakeProfile.MatchOrder order = new WakeProfile.MatchOrder(mixed, new long[]{300, 200, 100});
        check(order.match(yes, false) == id && order.match(yes, true) == id);
        check(order.match(no, true) == -1 && order.match(null, true) == 0);
        check(mixed.undo(true).added.get(1) == id);
        WakeProfile removed = mixed.removeFilter(id);
        check(!removed.rejects(yes) && removed.rejects(no) && removed.positive.size() == 1);
        check(removed.added.get(1).equals(mixed.added.get(2)) && removed.removeFilter(id) == removed);
        check(removed.undo(true).added.equals(old.added));
        check(bank.feedback(new WakeProfile()).ready());
        for (int i=0; i<105; i++) p = p.add(yes,false).add(no,true);
        p = WakeProfile.decode(p.encode());
        check(p.positive.size()==20 && p.negative.size()==100 && p.added.size()==100);
        check(p.match(no, .16) == p.added.get(0) && !p.rejects(yes));
        WakeProfile.MatchOrder restored = new WakeProfile.MatchOrder(p, java.util.stream.LongStream.range(0,100).toArray());
        check(restored.match(no, true) == p.added.get(99) && restored.match(yes, true) == 0);
        if (args.length > 0) {
            for (int n : new int[]{20, 100}) {
                for (boolean mixedLengths : new boolean[]{false, true}) {
                    WakeProfile misses = new WakeProfile();
                    for (int i=0; i<n; i++) {
                        int length = mixedLengths ? 8+i%93 : 40;
                        float[][] ref = new float[length][];
                        for (int j=0; j<length; j++) ref[j] = no[j%no.length];
                        misses = misses.add(ref, true);
                    }
                    WakeProfile.MatchOrder fast = new WakeProfile.MatchOrder(misses, new long[n]);
                    for (boolean optimized : new boolean[]{false, true}) {
                        long[] latency = new long[60];
                        for (int i=-15; i<latency.length; i++) {
                            long start = System.nanoTime();
                            check((optimized ? fast.match(yes, false) : misses.match(yes, .16)) == 0);
                            if (i >= 0) latency[i] = System.nanoTime()-start;
                        }
                        java.util.Arrays.sort(latency);
                        System.out.println(n + (mixedLengths ? " mixed" : " equal") +
                                (optimized ? " optimized" : " reference") + " miss median/p95 ms: "
                                + latency[30]/1e6 + "/" + latency[56]/1e6);
                    }
                }
                WakeProfile filters = new WakeProfile().add(yes, true);
                for (int i=1; i<n; i++) filters = filters.add(no, true);
                WakeProfile.MatchOrder scan = new WakeProfile.MatchOrder(filters, new long[n]);
                long expected = filters.added.get(0);
                long[] times = new long[100];
                for (boolean promote : new boolean[]{false, true}) {
                    for (int i=-30; i<times.length; i++) {
                        long start = System.nanoTime();
                        check(scan.match(yes, promote) == expected);
                        if (i >= 0) times[i] = System.nanoTime()-start;
                    }
                    java.util.Arrays.sort(times);
                    System.out.println(n + " filters, 40-frame " + (promote ? "repeat" : "last-position")
                            + " median/p95 ms: " + times[50]/1e6 + "/" + times[94]/1e6);
                }
            }
        }
        try { WakeProfile.decode("AQEF"); throw new AssertionError("truncated profile"); }
        catch (IllegalArgumentException expected) { }
        System.out.println("Voice profiles: migration, streaming, isolation, feedback, undo and limits passed");
    }

    static float[][] run(VoiceBank bank, int only, boolean alternate) {
        return run(bank, only, alternate, null);
    }

    static float[][] run(VoiceBank bank, int only, boolean alternate, SpeechLab.Weighted weighted) {
        PersonalDetector detector = new PersonalDetector(bank, only, bank.feedback::rejects, weighted);
        short[] silence = new short[1600];
        for (int i=0; i<70; i++) check(detector.feed(silence, 1600, -60) == null);
        for (int i=0; i<12; i++) {
            if (weighted != null) weighted.advance(1600);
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
