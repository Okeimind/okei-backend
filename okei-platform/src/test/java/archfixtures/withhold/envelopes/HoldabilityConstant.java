package archfixtures.withhold.envelopes;

import java.sql.ResultSet;

/** Isca: a constante é inlinada pelo compilador e só aparece na fonte. */
public class HoldabilityConstant {

  static final int HOLDABILITY = ResultSet.HOLD_CURSORS_OVER_COMMIT;
}
