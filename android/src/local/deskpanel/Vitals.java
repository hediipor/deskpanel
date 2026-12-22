package local.deskpanel;

/** Judges how the phone is doing. No Android in here, so it runs and is tested on any computer. */
final class Vitals {
    static final int FINE = 0, CARE = 1, BAD = 2;
    static final int ENOUGH = 80; // a battery that sits above this on a charger wears out and can swell

    int level, tenths; // battery percent, and its temperature in tenths of a degree
    boolean plugged, faulty;
    long freeStorage = Long.MAX_VALUE;
    int signal; // Wi-Fi in dBm, 0 when unknown

    private int from = -1, last = -1;
    private long since;
    private boolean wasPlugged;

    /** {how bad, the comment, two words for Home (0: nothing to say)}, the most urgent first. */
    int[] judge() {
        if (tenths >= 450) return new int[]{BAD, plugged ? R.string.too_hot_plugged : R.string.too_hot, R.string.too_hot_short};
        if (faulty) return new int[]{BAD, R.string.battery_fault, R.string.battery_fault_short};
        if (tenths >= 400) return new int[]{CARE, plugged ? R.string.warming_plugged : R.string.warming, R.string.warming_short};
        if (!plugged && level <= 15) return new int[]{BAD, R.string.charge_now, R.string.charge_short};
        if (plugged && level >= ENOUGH) return new int[]{CARE, R.string.unplug, R.string.unplug_short};
        if (plugged && tenths < 0) return new int[]{CARE, R.string.too_cold, R.string.too_cold_short};
        if (!plugged && level <= 30) return new int[]{CARE, R.string.charge_soon, R.string.charge_short};
        if (freeStorage < 500000000L) return new int[]{CARE, R.string.storage_low, 0};
        if (signal <= -80) return new int[]{CARE, R.string.weak_wifi, 0};
        return new int[]{FINE, plugged ? R.string.charging_well : R.string.phone_fine, 0};
    }

    /**
     * Seconds until the battery is empty, or charged enough while it is plugged in, at the pace seen so far.
     * -1 until it has moved two percent. Call it with every new reading.
     */
    long left(long seconds) {
        if (last < 0 || plugged != wasPlugged) from = -1; // the first percent has already begun, so wait for the next
        else if (level != last && (from < 0 || (level > last) != plugged)) {
            from = level;
            since = seconds;
        }
        last = level;
        wasPlugged = plugged;
        int moved = from < 0 ? 0 : Math.abs(level - from), togo = plugged ? ENOUGH - level : level;
        return moved < 2 || togo <= 0 ? -1 : (seconds - since) * togo / moved;
    }
}
