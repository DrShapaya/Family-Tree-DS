package ru.drshapaya.androidft2;

final class Relation {
    String id;
    String type;
    String from;
    String to;
    String side = "right";
    /** Encounter order for links supplied by an ordered import. Zero means no preference. */
    int importOrder;
    /** Partner links only: see {@link PartnerStatus}. */
    String status = PartnerStatus.PARTNERS;

    Relation(String id, String type, String from, String to) {
        this.id = id;
        this.type = type;
        this.from = from;
        this.to = to;
    }

    Relation(String id, String type, String from, String to, String side) {
        this(id, type, from, to);
        this.side = "left".equals(side) ? "left" : "right";
    }
}
