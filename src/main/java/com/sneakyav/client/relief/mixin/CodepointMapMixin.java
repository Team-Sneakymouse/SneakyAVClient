package com.sneakyav.client.relief.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.sneakyav.client.relief.CharTable;
import com.sneakyav.client.relief.FontSheets;
import net.minecraft.client.gui.font.CodepointMap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.ModifyConstant;

import java.util.function.IntFunction;

/** Keeps what a font has per character in a {@link CharTable}. Minecraft's own tables stay empty. */
@Mixin(CodepointMap.class)
abstract class CodepointMapMixin<T> {

    @Unique
    private final CharTable sneakyavclient$table = new CharTable();

    @ModifyConstant(method = "<init>", constant = {@Constant(intValue = 256), @Constant(intValue = 4352)})
    private int sneakyavclient$size(int size) {
        return FontSheets.ON ? 0 : size;
    }

    @WrapMethod(method = "clear")
    private void sneakyavclient$clear(Operation<Void> theirs) {
        sneakyavclient$table.clear();
        theirs.call();
    }

    @SuppressWarnings("unchecked")
    @WrapMethod(method = "get")
    private T sneakyavclient$get(int character, Operation<T> theirs) {
        return FontSheets.ON ? (T) sneakyavclient$table.get(character) : theirs.call(character);
    }

    @SuppressWarnings("unchecked")
    @WrapMethod(method = "put")
    private T sneakyavclient$put(int character, T value, Operation<T> theirs) {
        return FontSheets.ON ? (T) sneakyavclient$table.put(character, value) : theirs.call(character, value);
    }

    @SuppressWarnings("unchecked")
    @WrapMethod(method = "computeIfAbsent")
    private T sneakyavclient$computeIfAbsent(int character, IntFunction<T> make, Operation<T> theirs) {
        if (!FontSheets.ON) return theirs.call(character, make);
        T value = (T) sneakyavclient$table.get(character);
        if (value == null) sneakyavclient$table.put(character, value = make.apply(character));
        return value;
    }

    @SuppressWarnings("unchecked")
    @WrapMethod(method = "remove")
    private T sneakyavclient$remove(int character, Operation<T> theirs) {
        if (!FontSheets.ON) return theirs.call(character);
        return sneakyavclient$table.get(character) == null ? null : (T) sneakyavclient$table.put(character, null);
    }

    @SuppressWarnings("unchecked")
    @WrapMethod(method = "forEach")
    private void sneakyavclient$forEach(CodepointMap.Output<T> each, Operation<Void> theirs) {
        if (FontSheets.ON) sneakyavclient$table.forEach((character, value) -> each.accept(character, (T) value));
        else theirs.call(each);
    }
}
