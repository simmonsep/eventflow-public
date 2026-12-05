package com.eventflow.delivery;

/**
 * Where a delivery actually goes. An interface rather than a direct HttpClient call so the worker can
 * be tested against a controlled receiver without a socket, and so a notification adapter can be
 * added in Phase E without touching the retry logic.
 */
public interface TargetSender {

    SendOutcome send(DeliveryRecord delivery, DeliveryTarget target);
}
