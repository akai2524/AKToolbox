package dev.ak.toolbox.charge;

import android.content.Context;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

final class ChargingHistory {
    private ChargingHistory() {}

    static List<Session> list(Context context) throws IOException {
        String output = requireOutput(ModuleControl.historyList(context));
        List<Session> sessions = new ArrayList<>();
        for (String line : output.split("\\r?\\n")) {
            String[] columns = line.split("\\t", -1);
            if (columns.length != 4 || !ModuleControl.validSession(columns[0])) {
                continue;
            }
            try {
                long started = Long.parseLong(columns[1]);
                long duration = Long.parseLong(columns[2]);
                String active = columns[3];
                if (started > 0 && started <= Long.MAX_VALUE / 1000 && duration >= 0
                        && ("0".equals(active) || "1".equals(active))) {
                    sessions.add(new Session(columns[0], started, duration, "1".equals(active)));
                }
            } catch (NumberFormatException ignored) {
                // A malformed record does not hide the rest of the history.
            }
        }
        if (!output.isEmpty() && sessions.isEmpty()) {
            throw new IOException("无法读取充电历史。");
        }
        return sessions;
    }

    static List<Sample> samples(Context context, String id) throws IOException {
        String output = requireOutput(ModuleControl.historySamples(context, id));
        List<Sample> samples = new ArrayList<>();
        long previousElapsed = -1;
        for (String line : output.split("\\r?\\n")) {
            String[] columns = line.split("\\t", -1);
            if (columns.length != 7 && columns.length != 8) {
                continue;
            }
            try {
                long elapsed = Long.parseLong(columns[0]);
                if (elapsed <= previousElapsed) {
                    continue;
                }
                Integer percent = metric(columns[1], 0, 100);
                Integer temperature = metric(columns[2], -1000, 1500);
                Integer current = metric(columns[3], -100_000_000, 100_000_000);
                Integer voltage = metric(columns[4], 1, 30_000_000);
                samples.add(new Sample(elapsed, percent, temperature, current, voltage,
                        label(columns[5]), label(columns[6]), columns.length == 8 ? label(columns[7]) : ""));
                previousElapsed = elapsed;
            } catch (NumberFormatException ignored) {
                // An incomplete sample is ignored. Remaining samples keep their recorded times.
            }
        }
        if (!output.isEmpty() && samples.isEmpty()) {
            throw new IOException("无法读取这次充电的曲线。");
        }
        return samples;
    }

    private static String requireOutput(ModuleControl.Result result) throws IOException {
        if (!result.success) {
            throw new IOException(result.text);
        }
        return result.text;
    }

    private static Integer metric(String value, int minimum, int maximum) {
        if ("-".equals(value)) {
            return null;
        }
        try {
            int metric = Integer.parseInt(value);
            return metric >= minimum && metric <= maximum ? metric : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static String label(String value) {
        return "-".equals(value) ? "" : value;
    }

    static final class Session {
        final String id;
        final long startedAtSeconds;
        final long durationSeconds;
        final boolean active;

        Session(String id, long startedAtSeconds, long durationSeconds, boolean active) {
            this.id = id;
            this.startedAtSeconds = startedAtSeconds;
            this.durationSeconds = durationSeconds;
            this.active = active;
        }
    }

    static final class Sample {
        final long elapsedSeconds;
        final Integer percent;
        final Integer temperatureDeciC;
        final Integer currentMicroA;
        final Integer voltageMicroV;
        final String mode;
        final String state;
        final String reason;

        Sample(long elapsedSeconds, Integer percent, Integer temperatureDeciC, Integer currentMicroA,
               Integer voltageMicroV, String mode, String state, String reason) {
            this.elapsedSeconds = elapsedSeconds;
            this.percent = percent;
            this.temperatureDeciC = temperatureDeciC;
            this.currentMicroA = currentMicroA;
            this.voltageMicroV = voltageMicroV;
            this.mode = mode;
            this.state = state;
            this.reason = reason;
        }
    }
}
