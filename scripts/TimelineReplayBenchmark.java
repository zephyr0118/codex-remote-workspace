import java.util.Arrays;
import java.util.Locale;
import local.codex.remote.Timeline;

/** JVM comparison for reducer publication. The Android frame benchmark is separate. */
class TimelineReplayBenchmark {
    private static long run() {
        Timeline timeline = new Timeline();
        for (int i = 0; i < 5_000; i++) timeline.sent("message-" + i, "历史消息 " + i);
        timeline.acceptDelta("item/agentMessage/delta", "current", "reply", "开", 0);
        timeline.view();
        long started = System.nanoTime();
        int checksum = 0;
        for (int i = 0; i < 1_000; i++) {
            timeline.acceptDelta("item/agentMessage/delta", "current", "reply", "字", 0);
            var rows = timeline.view().rows();
            checksum += rows.get(5_000).text().length();
        }
        long elapsed = System.nanoTime() - started;
        if (checksum != 501_500) throw new AssertionError("unexpected reducer output");
        return elapsed;
    }

    public static void main(String[] args) {
        for (int warmup = 0; warmup < 4; warmup++) run();
        double[] samples = new double[9];
        for (int index = 0; index < samples.length; index++) samples[index] = run() / 1_000_000.0;
        Arrays.sort(samples);
        System.out.printf(Locale.ROOT, "rows=5001 deltas=1000 times_ms=%s median_ms=%.2f%n",
            Arrays.toString(samples), samples[samples.length / 2]);
    }
}
