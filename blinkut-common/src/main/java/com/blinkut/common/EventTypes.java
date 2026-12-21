package com.blinkut.common;

public final class EventTypes {
    public static final String STREAM_EVENTS = "blinkut:events";

    public static final String INVENTORY_SEEDED = "inventory.seeded";
    public static final String INVENTORY_RESERVED = "inventory.reserved";
    public static final String INVENTORY_CONFIRMED = "inventory.confirmed";
    public static final String INVENTORY_RELEASED = "inventory.released";
    public static final String ORDER_CREATED = "order.created";
    public static final String ORDER_CONFIRMED = "order.confirmed";
    public static final String ORDER_FAILED = "order.failed";

    private EventTypes() {}
}
