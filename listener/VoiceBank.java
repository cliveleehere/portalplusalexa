package local.portal.listener;

import java.nio.charset.StandardCharsets;
import java.util.*;

/** Immutable snapshot shared by the controls and recorder. */
final class VoiceBank {
    static final int LIMIT = 8;
    static final class Person {
        final String name;
        final boolean enabled;
        final WakeProfile examples;
        Person(String name, boolean enabled, WakeProfile examples) {
            this.name = name;
            this.enabled = enabled;
            this.examples = examples;
        }
        boolean ready() { return enabled && examples.positive.size() >= 2; }
    }

    final List<Person> people;
    final WakeProfile feedback;

    VoiceBank() { this(Collections.singletonList(new Person("Household", true, new WakeProfile())), new WakeProfile()); }
    private VoiceBank(List<Person> people, WakeProfile feedback) {
        this.people = Collections.unmodifiableList(people);
        this.feedback = feedback;
    }

    boolean ready() {
        for (Person p : people) if (p.ready()) return true;
        return false;
    }

    VoiceBank feedback(WakeProfile data) { return new VoiceBank(people, data); }

    VoiceBank update(int index, String name, boolean enabled, WakeProfile data) {
        name = name.trim();
        if (name.isEmpty() || name.length() > 32) throw new IllegalArgumentException("Use 1–32 characters");
        List<Person> copy = new ArrayList<>(people);
        for (int i = 0; i < copy.size(); i++)
            if (i != index && copy.get(i).name.equalsIgnoreCase(name))
                throw new IllegalArgumentException("That name is already in use");
        Person person = new Person(name, enabled, data);
        if (index == copy.size()) {
            if (index >= LIMIT) throw new IllegalArgumentException("Profile limit reached");
            copy.add(person);
        } else copy.set(index, person);
        return new VoiceBank(copy, feedback);
    }

    VoiceBank examples(int index, WakeProfile data) {
        Person p = people.get(index);
        return update(index, p.name, p.enabled, data);
    }

    VoiceBank remove(int index) {
        List<Person> copy = new ArrayList<>(people);
        copy.remove(index);
        return copy.isEmpty() ? new VoiceBank().feedback(feedback) : new VoiceBank(copy, feedback);
    }

    String encode() {
        StringBuilder out = new StringBuilder("2:").append(feedback.encode());
        for (Person p : people) {
            out.append(':').append(Base64.getEncoder().encodeToString(p.name.getBytes(StandardCharsets.UTF_8)))
                    .append(':').append(p.enabled ? '1' : '0').append(':').append(p.examples.encode());
        }
        return out.toString();
    }

    static VoiceBank decode(String stored) {
        if (!stored.startsWith("2:")) {
            WakeProfile old = WakeProfile.decode(stored);
            return new VoiceBank().examples(0, new WakeProfile(old.positive, Collections.emptyList(), Collections.emptyList()))
                    .feedback(new WakeProfile(Collections.emptyList(), old.negative, old.added));
        }
        String[] fields = stored.split(":", -1);
        if (fields.length < 5 || (fields.length - 2) % 3 != 0) throw new IllegalArgumentException();
        VoiceBank bank = new VoiceBank().feedback(WakeProfile.decode(fields[1]));
        for (int i = 2; i < fields.length; i += 3) {
            String name = new String(Base64.getDecoder().decode(fields[i]), StandardCharsets.UTF_8);
            bank = bank.update((i-2)/3, name, fields[i+1].equals("1"), WakeProfile.decode(fields[i+2]));
        }
        return bank;
    }
}
