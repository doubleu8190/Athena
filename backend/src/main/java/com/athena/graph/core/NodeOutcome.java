package com.athena.graph.core;

public sealed interface NodeOutcome
        permits StateUpdate, Command, SendBatch, InterruptSignal {
}
