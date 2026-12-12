package com.athena.config;

import com.athena.common.enums.CodedEnum;
import org.springframework.core.convert.converter.Converter;
import org.springframework.core.convert.converter.ConverterFactory;

/**
 * Spring MVC 请求参数枚举转换工厂：支持按 {@link CodedEnum#value()}（或枚举名）绑定查询参数与路径变量。
 */
@SuppressWarnings({"rawtypes", "unchecked"})
public final class CodedEnumConverterFactory implements ConverterFactory<String, CodedEnum> {

    @Override
    public <T extends CodedEnum> Converter<String, T> getConverter(Class<T> targetType) {
        return new StringToCodedEnumConverter<>(targetType);
    }

    private static final class StringToCodedEnumConverter<T extends CodedEnum>
            implements Converter<String, T> {

        private final Class<T> enumType;

        private StringToCodedEnumConverter(Class<T> enumType) {
            this.enumType = enumType;
        }

        @Override
        public T convert(String source) {
            if (source == null || source.isBlank()) {
                return null;
            }
            String trimmed = source.trim();
            for (T constant : enumType.getEnumConstants()) {
                if (constant.value().equals(trimmed)
                        || ((Enum<?>) constant).name().equalsIgnoreCase(trimmed)) {
                    return constant;
                }
            }
            throw new IllegalArgumentException(
                    "Invalid value '" + source + "' for enum " + enumType.getSimpleName());
        }
    }
}
