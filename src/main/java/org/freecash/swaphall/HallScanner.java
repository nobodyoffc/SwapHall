package org.freecash.swaphall;

import java.sql.SQLException;
import static org.freecash.swaphall.Model.*;

/** No clock, wallet hint or page boundary can independently advance a chain. */
public final class HallScanner {
    private final Ledger ledger;
    private final Source fch;
    private final Source other;

    /** {@code other} reads the coin paired with FCH. */
    public HallScanner(Ledger ledger, Source fch, Source other) {
        this.ledger = ledger;
        this.fch = fch;
        this.other = other;
    }

    /** Reuse the host's existing FUDP service session. Never boot a full FapiServer here. */
    public static HallScanner light(Ledger ledger, config.Settings settings, Source fchCheck, Source bch) {
        return new HallScanner(ledger,new FapiSource(settings::getUpstreamFapiClient,fchCheck),bch);
    }

    public synchronized Status scan() throws SQLException {
        return scan(false);
    }

    // A provider quota failure can be detected before any paid FAPI queries.
    synchronized Status scan(boolean otherFirst) throws SQLException {
        Status start = ledger.status();
        if (start.coverage() == Coverage.FORK) return start;
        Tips tips = start.tips();
        try {
            Network quote=tips.quote();
            Window right=otherFirst ? read(other,quote,tips.get(quote)) : null;
            Window left=read(fch,Network.FCH,tips.fch());
            if (!otherFirst) right=read(other,quote,tips.get(quote));
            ledger.commit(tips,left,right);
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            ledger.fail(e instanceof Fork);
            // Upstream exception text can contain credentials or private connection details.
            System.err.println("Scan paused (" + e.getClass().getSimpleName() + "). Check sources and checkpoints.");
        }
        return ledger.status();
    }

    private Window read(Source source,Network network,Head after) throws Exception {
        Window result=source.read(after,ledger.config().watches(network).keySet());
        result.verify(after);
        return result;
    }
}
