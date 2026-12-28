package io.github.engabdelrahmanmostafa.egypay.conformance.handlers;

import io.github.engabdelrahmanmostafa.egypay.conformance.drivervec.FawaterakVec;
import io.github.engabdelrahmanmostafa.egypay.conformance.drivervec.FawryVec;
import io.github.engabdelrahmanmostafa.egypay.conformance.drivervec.GeideaVec;
import io.github.engabdelrahmanmostafa.egypay.conformance.drivervec.KashierVec;
import io.github.engabdelrahmanmostafa.egypay.conformance.drivervec.MyfatoorahVec;
import io.github.engabdelrahmanmostafa.egypay.conformance.drivervec.OpayVec;
import io.github.engabdelrahmanmostafa.egypay.conformance.drivervec.PaymobVec;
import io.github.engabdelrahmanmostafa.egypay.conformance.drivervec.PaypalVec;
import io.github.engabdelrahmanmostafa.egypay.conformance.drivervec.PayskyVec;
import io.github.engabdelrahmanmostafa.egypay.conformance.drivervec.PaytabsVec;
import io.github.engabdelrahmanmostafa.egypay.conformance.drivervec.StripeVec;
import io.github.engabdelrahmanmostafa.egypay.conformance.drivervec.XpayVec;

/** Each driver's signature.* and status_map.* functions. */
public final class DriverVecHandlers {
  private DriverVecHandlers() {}

  public static void register() {
    FawaterakVec.register();
    FawryVec.register();
    GeideaVec.register();
    KashierVec.register();
    MyfatoorahVec.register();
    OpayVec.register();
    PaymobVec.register();
    PaypalVec.register();
    PayskyVec.register();
    PaytabsVec.register();
    StripeVec.register();
    XpayVec.register();
  }
}
