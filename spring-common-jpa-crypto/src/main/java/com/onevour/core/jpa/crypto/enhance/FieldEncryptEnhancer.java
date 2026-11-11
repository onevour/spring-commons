package com.onevour.core.jpa.crypto.enhance;

import com.onevour.core.jpa.crypto.FieldEncrypt;
import com.onevour.core.jpa.crypto.runtime.FieldEncryptEnhanced;
import com.onevour.core.jpa.crypto.runtime.FieldEncryptRuntime;
import com.onevour.core.jpa.crypto.runtime.FieldEncryptState;
import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.build.Plugin;
import net.bytebuddy.description.field.FieldDescription;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.modifier.FieldPersistence;
import net.bytebuddy.description.modifier.Ownership;
import net.bytebuddy.description.modifier.SyntheticState;
import net.bytebuddy.description.modifier.Visibility;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.dynamic.ClassFileLocator;
import net.bytebuddy.dynamic.DynamicType;
import net.bytebuddy.implementation.FieldAccessor;
import net.bytebuddy.implementation.Implementation;
import net.bytebuddy.implementation.MethodCall;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.pool.TypePool;

import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

import static net.bytebuddy.matcher.ElementMatchers.isAbstract;
import static net.bytebuddy.matcher.ElementMatchers.isNative;
import static net.bytebuddy.matcher.ElementMatchers.nameStartsWith;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.not;

/**
 * Plugin build Byte Buddy: untuk setiap class yang mendeklarasikan field {@code @FieldEncrypt}
 * <ul>
 *   <li>menambah field transient {@code $$_fe_state} dan interface {@link FieldEncryptEnhanced};</li>
 *   <li>menambah {@code $$_fe_read_<field>()} / {@code $$_fe_write_<field>(String)} yang memanggil
 *   {@link FieldEncryptRuntime};</li>
 *   <li>mengganti setiap GETFIELD / PUTFIELD field tersebut di method class itu sendiri (termasuk getter / setter /
 *   toString / equals hasil Lombok) dengan panggilan accessor di atas.</li>
 * </ul>
 * Akses field dari class lain (inner class, subclass, reflection) tidak diubah: field sebaiknya {@code private}.
 * Argumen opsional: regex nama class yang dilewati.
 */
public class FieldEncryptEnhancer implements Plugin {

    static final String READ = "$$_fe_read_";
    static final String WRITE = "$$_fe_write_";
    static final String STATE = "$$_fe_state";

    private final Pattern exclude;

    public FieldEncryptEnhancer() {
        this(null);
    }

    public FieldEncryptEnhancer(String excludeRegex) {
        this.exclude = excludeRegex == null || excludeRegex.isEmpty() ? null : Pattern.compile(excludeRegex);
    }

    @Override
    public boolean matches(TypeDescription type) {
        if (type.isInterface() || type.isAnnotation()) return false;
        if (exclude != null && exclude.matcher(type.getName()).matches()) return false;
        if (encrypted(type).isEmpty()) return false;
        // sudah di-enhance (build ulang tanpa clean)
        return type.getDeclaredMethods().filter(nameStartsWith(READ)).isEmpty();
    }

    private static Set<String> encrypted(TypeDescription type) {
        Set<String> names = new HashSet<>();
        for (FieldDescription.InDefinedShape f : type.getDeclaredFields()) {
            if (f.getDeclaredAnnotations().isAnnotationPresent(FieldEncrypt.class)) names.add(f.getName());
        }
        return names;
    }

    @Override
    public DynamicType.Builder<?> apply(DynamicType.Builder<?> builder, TypeDescription type,
                                        ClassFileLocator locator) {
        Set<String> names = encrypted(type);
        for (FieldDescription.InDefinedShape f : type.getDeclaredFields()) {
            if (!names.contains(f.getName())) continue;
            if (f.isStatic() || !f.getType().asErasure().represents(String.class)) {
                throw new IllegalStateException(type.getName() + "." + f.getName() + ": @FieldEncrypt hanya untuk field String non-static");
            }
        }
        if (!type.isAssignableTo(FieldEncryptEnhanced.class)) {
            builder = builder
                    .defineField(STATE, FieldEncryptState.class, Visibility.PRIVATE, FieldPersistence.TRANSIENT, SyntheticState.SYNTHETIC)
                    .implement(FieldEncryptEnhanced.class)
                    .method(named("$$_fe_getState")).intercept(FieldAccessor.ofField(STATE))
                    .method(named("$$_fe_setState")).intercept(FieldAccessor.ofField(STATE));
        }
        for (String n : names) {
            builder = builder
                    .defineMethod(READ + n, String.class, Visibility.PUBLIC, Ownership.MEMBER, SyntheticState.SYNTHETIC)
                    .intercept(MethodCall.invoke(Methods.READ).withThis().with(n).withField(n))
                    .defineMethod(WRITE + n, void.class, Visibility.PUBLIC, Ownership.MEMBER, SyntheticState.SYNTHETIC)
                    .withParameters(String.class)
                    .intercept(MethodCall.invoke(Methods.WRITE).withThis().with(n).withField(n).withArgument(0)
                            .setsField(named(n)));
        }
        return builder.visit(new AsmVisitorWrapper.ForDeclaredMethods()
                .invokable(not(nameStartsWith("$$_fe_")).and(not(isAbstract())).and(not(isNative())), new Rewrite(names)));
    }

    @Override
    public void close() {
    }

    /** GETFIELD / PUTFIELD field terenkripsi milik class ini → accessor */
    private static final class Rewrite implements AsmVisitorWrapper.ForDeclaredMethods.MethodVisitorWrapper {

        private final Set<String> names;

        Rewrite(Set<String> names) {
            this.names = names;
        }

        @Override
        public MethodVisitor wrap(TypeDescription type, MethodDescription method, MethodVisitor mv,
                                  Implementation.Context context, TypePool pool, int writerFlags, int readerFlags) {
            String owner = type.getInternalName();
            return new MethodVisitor(Opcodes.ASM9, mv) {
                @Override
                public void visitFieldInsn(int opcode, String fieldOwner, String name, String descriptor) {
                    if (fieldOwner.equals(owner) && names.contains(name)) {
                        if (opcode == Opcodes.GETFIELD) {
                            super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, owner, READ + name, "()Ljava/lang/String;", false);
                            return;
                        }
                        if (opcode == Opcodes.PUTFIELD) {
                            super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, owner, WRITE + name, "(Ljava/lang/String;)V", false);
                            return;
                        }
                    }
                    super.visitFieldInsn(opcode, fieldOwner, name, descriptor);
                }
            };
        }
    }

    private static final class Methods {
        static final java.lang.reflect.Method READ;
        static final java.lang.reflect.Method WRITE;

        static {
            try {
                READ = FieldEncryptRuntime.class.getMethod("read", Object.class, String.class, String.class);
                WRITE = FieldEncryptRuntime.class.getMethod("write", Object.class, String.class, String.class, String.class);
            } catch (NoSuchMethodException e) {
                throw new ExceptionInInitializerError(e);
            }
        }
    }
}
