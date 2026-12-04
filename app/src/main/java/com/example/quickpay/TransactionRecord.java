package com.example.quickpay;

/** Immutable local projection of a transaction returned by the Supabase-backed cache. */
public final class TransactionRecord {
    public final long id;
    public final String sender;
    public final String receiver;
    public final double amount;
    public final String status;
    public final String time;

    public TransactionRecord(long id, String sender, String receiver, double amount, String status, String time) {
        this.id = id;
        this.sender = sender;
        this.receiver = receiver;
        this.amount = amount;
        this.status = status;
        this.time = time;
    }
}
