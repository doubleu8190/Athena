package com.athena.common;

import java.util.Objects;

// 以三态类型替代可为 null 的 Optional，避免字段解包时出现空指针。
public sealed interface PatchField<T>
        permits PatchField.Absent, PatchField.Cleared, PatchField.Present {

    record Absent<T>() implements PatchField<T> {
        private static final Absent<?> INSTANCE = new Absent<>();
    }

    record Cleared<T>() implements PatchField<T> {
        private static final Cleared<?> INSTANCE = new Cleared<>();
    }

    record Present<T>(T value) implements PatchField<T> {
        public Present {
            Objects.requireNonNull(value, "Present PatchField value must not be null");
        }
    }

    @SuppressWarnings("unchecked")
    static <T> PatchField<T> absent() {
        return (PatchField<T>) Absent.INSTANCE;
    }

    @SuppressWarnings("unchecked")
    static <T> PatchField<T> cleared() {
        return (PatchField<T>) Cleared.INSTANCE;
    }

    static <T> PatchField<T> of(T value) {
        return new Present<>(value);
    }

    static <T> PatchField<T> normalize(PatchField<T> field) {
        return field == null ? absent() : field;
    }

    default boolean isSpecified() {
        return !(this instanceof Absent<?>);
    }

    default T orNull() {
        return this instanceof Present<T>(T value) ? value : null;
    }
}
