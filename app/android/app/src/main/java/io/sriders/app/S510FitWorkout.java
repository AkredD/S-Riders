package io.sriders.app;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import io.sriders.app.LocalLibrary.WorkoutStep;
import io.sriders.app.LocalLibrary.WorkoutStepType;

/** Encodes the timed ZWO, ERG and MRC steps the S510 workout parser can run. */
final class S510FitWorkout {
    private static final int RAW_STEPS = 64;
    private static final int EXPANDED_STEPS = 96;
    private static final int NAME_LENGTH = 16;
    private static final int ENUM = 0;
    private static final int U16 = 0x84;
    private static final int U32 = 0x86;
    private static final int STRING = 7;

    private S510FitWorkout() {}

    static byte[] encode(Path source, long size, String title, LocalLibrary.Format format) throws IOException {
        String fileName = "workout." + format.name().toLowerCase(java.util.Locale.ROOT);
        FileImport.Parsed workout = FileImport.workoutForDevice(source, size, fileName, RAW_STEPS);
        if (workout.kind != LocalLibrary.Kind.WORKOUT || workout.format != format || format == LocalLibrary.Format.FIT
                || workout.workoutStepCount == 0 || workout.workoutStepCount > RAW_STEPS) {
            throw new IOException("The workout is outside the S510 step limits.");
        }

        ByteBuffer data = ByteBuffer.allocate(128 + workout.workoutStepCount * 22).order(ByteOrder.LITTLE_ENDIAN);
        S510FitCourse.define(data, 0, 0, 0, 1, ENUM, 1, 2, U16, 2, 2, U16, 4, 4, U32);
        data.put((byte) 0).put((byte) 5).putShort((short) 255).putShort((short) 0).putInt(0);
        S510FitCourse.define(data, 1, 26, 8, NAME_LENGTH, STRING, 6, 2, U16, 4, 1, ENUM);
        data.put((byte) 1).put(name(title)).putShort((short) workout.workoutStepCount).put((byte) 2);
        S510FitCourse.define(data, 2, 27, 254, 2, U16, 1, 1, ENUM, 2, 4, U32, 3, 1, ENUM, 4, 4, U32,
                5, 4, U32, 6, 4, U32, 7, 1, ENUM);

        int expanded = 0;
        for (int i = 0; i < workout.workoutSteps.size(); i++) {
            WorkoutStep step = workout.workoutSteps.get(i);
            data.put((byte) 2).putShort((short) i);
            if (step.type == WorkoutStepType.REPEAT) {
                if (i < 2 || step.repeatCount < 2 || step.repeatCount > EXPANDED_STEPS / 2) {
                    throw new IOException("The workout has unsupported repetitions.");
                }
                expanded += 2 * (step.repeatCount - 1);
                data.put((byte) 6).putInt(i - 2).put((byte) 2).putInt(step.repeatCount).putInt(0).putInt(0).put((byte) 0);
            } else {
                expanded++;
                putTimedStep(data, step);
            }
            if (expanded > EXPANDED_STEPS) throw new IOException("The workout has too many steps for the S510.");
        }
        return S510FitCourse.wrap(data);
    }

    private static void putTimedStep(ByteBuffer data, WorkoutStep step) throws IOException {
        if (step.durationSeconds <= 0 || step.durationSeconds > 86_400 || step.type == WorkoutStepType.OTHER) {
            throw new IOException("The S510 needs a known duration for each step.");
        }
        int target = 2;
        int low = 0;
        int high = 0;
        if (Double.isFinite(step.powerLow) && Double.isFinite(step.powerHigh)) {
            long maximum = step.powerPercent ? 1000 : 65535;
            if (step.powerLow < 0 || step.powerHigh > maximum) {
                throw new IOException("A workout power target is outside the S510 range.");
            }
            low = (int) Math.round(step.powerLow);
            high = (int) Math.round(step.powerHigh);
            target = 4;
            if (high == 0) {
                target = step.powerPercent ? 245 : 2;
                low = high = step.powerPercent ? 100_000 : 0;
            } else if (!step.powerPercent) {
                // Absolute zero watts has no separate value in a FIT power band.
                low = Math.max(1, low) + 1000;
                high += 1000;
            }
        }
        int intensity = switch (step.type) {
            case WARMUP -> 2;
            case COOLDOWN -> 3;
            case RECOVERY -> 4;
            default -> 0;
        };
        data.put((byte) 0).putInt((int) (step.durationSeconds * 1000)).put((byte) target).putInt(0)
                .putInt(low).putInt(high).put((byte) intensity);
    }

    private static byte[] name(String title) {
        String cleaned = S510FitCourse.asciiName(title);
        byte[] source = (cleaned.isEmpty() ? "Workout" : cleaned).getBytes(StandardCharsets.US_ASCII);
        byte[] field = new byte[NAME_LENGTH];
        System.arraycopy(source, 0, field, 0, Math.min(source.length, NAME_LENGTH - 1));
        return field;
    }
}
