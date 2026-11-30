package org.showjava.bench;

public final class Fixture {
    public static void main(String[] args) {
        System.out.println(evaluate(Integer.parseInt(args[0])));
    }

    public static int evaluate(int seed) {
        int score = Unit0000.method003(seed) + Unit0001.method023(seed);
        for (int index = 0; index < 4; index++) {
            switch (index) {
                case 0:
                    score += Parser.parse("8");
                    break;
                case 2:
                    score ^= Unit0002.method095(seed);
                    break;
                default:
                    score += index;
            }
        }
        return score + Parser.parse("invalid");
    }

    private static final class Parser {
        static int parse(String value) {
            try {
                return Integer.parseInt(value);
            } catch (NumberFormatException ignored) {
                return -1;
            }
        }
    }
}
