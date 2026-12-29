package com.xinxi.ecom.payment.payment;

/**
 * Outcome of the simulated cashier, see POST /api/v1/payments/{paymentId}/simulate.
 */
public enum SimulationOutcome {
    SUCCESS,
    FAILURE,
    EXPIRE
}
