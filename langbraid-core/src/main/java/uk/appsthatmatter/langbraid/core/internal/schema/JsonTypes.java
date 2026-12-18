// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.schema;

import java.lang.reflect.Constructor;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import uk.appsthatmatter.langbraid.core.schema.Description;

/** Finds the {@link JsonType} for a Java type, or explains why there isn't one. */
public final class JsonTypes {

    /** The records being described, to detect one that contains itself. */
    private final Set<Class<?>> open = new LinkedHashSet<>();

    private JsonTypes() {}

    /** @throws IllegalArgumentException if the record contains an unsupported type */
    public static JsonType of(Class<? extends Record> type) {
        return new JsonTypes().structure(type);
    }

    private JsonType find(Type type, String where) {
        if (type instanceof Class<?> c) {
            if (c == String.class) {
                return new JsonType.Text();
            }
            if (c == boolean.class || c == Boolean.class) {
                return new JsonType.Bool();
            }
            if (c == int.class || c == Integer.class) {
                return new JsonType.Whole(true);
            }
            if (c == long.class || c == Long.class) {
                return new JsonType.Whole(false);
            }
            if (c == double.class || c == Double.class) {
                return new JsonType.Decimal();
            }
            if (c.isEnum()) {
                return new JsonType.Choice(
                        Arrays.stream(c.getEnumConstants()).map(v -> (Enum<?>) v).toList());
            }
            if (c.isRecord()) {
                return structure(c);
            }
        }
        if (type instanceof ParameterizedType p && p.getRawType() == List.class) {
            return new JsonType.Array(find(p.getActualTypeArguments()[0], where));
        }
        throw new IllegalArgumentException(where + " has unsupported type " + type.getTypeName()
                + ". Use String, boolean, int, long, double, an enum, a record, a List of these,"
                + " or an Optional record component.");
    }

    private JsonType structure(Class<?> type) {
        if (!open.add(type)) {
            throw new IllegalArgumentException(type.getName() + " contains itself");
        }
        List<JsonType.Structure.Field> fields = new ArrayList<>();
        for (RecordComponent component : type.getRecordComponents()) {
            fields.add(field(component, type.getSimpleName() + "." + component.getName()));
        }
        open.remove(type);
        return new JsonType.Structure(constructor(type), List.copyOf(fields));
    }

    private JsonType.Structure.Field field(RecordComponent component, String where) {
        Type type = component.getGenericType();
        boolean optional =
                type instanceof ParameterizedType p && p.getRawType() == Optional.class;
        Type valueType =
                optional ? ((ParameterizedType) type).getActualTypeArguments()[0] : type;
        Description description = component.getAnnotation(Description.class);
        return new JsonType.Structure.Field(
                component.getName(),
                find(valueType, where),
                !optional,
                description == null ? null : description.value());
    }

    private static Constructor<?> constructor(Class<?> type) {
        Class<?>[] parameters = Arrays.stream(type.getRecordComponents())
                .map(RecordComponent::getType)
                .toArray(Class<?>[]::new);
        try {
            Constructor<?> constructor = type.getDeclaredConstructor(parameters);
            // Lets applications use records that are not public.
            constructor.setAccessible(true);
            return constructor;
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("Record without a canonical constructor: " + type, e);
        }
    }
}
