package org.videolan.vlc.addons;

import com.dokar.quickjs.QuickJs;
import com.dokar.quickjs.binding.AsyncFunctionBinding;
import com.dokar.quickjs.binding.FunctionBinding;

import kotlin.coroutines.Continuation;

/**
 * The place where the add-on engine talks to the QuickJS library for the three things that the library offers as inline
 * functions (evaluate, function and asyncFunction).
 *
 * Kotlin copies the body of an inline function into the code that calls it, and refuses to copy code that was built for Java 11
 * (as this library was) into this module, which is built for Java 8. The plain functions that those inline functions are built
 * on (evaluateInternal and defineBinding) are public in the compiled library, and Java does not mind where a call comes from.
 * The Kotlin code of the sandbox only sees the two small interfaces below.
 *
 * Like every Kotlin suspend function, evaluateInternal and the invoke function of an async binding take the continuation of the
 * caller as their last argument and return either the value or the marker that says the call was suspended. QuickJsSandbox
 * passes both through with the intrinsics of the standard library.
 */
public final class QuickJsBridge {
    private QuickJsBridge() {
    }

    /** A function of the script that answers at once. The arguments are the values of the script as the library converts them. */
    public interface Native {
        String call(Object[] args);
    }

    /**
     * A function of the script that answers later (the script sees a promise). It returns the answer or the suspended marker.
     * The continuation is a kotlin.coroutines.Continuation; it is typed as Object here because Kotlin reads a method with a
     * Continuation as its last parameter as a suspend function and then does not accept an ordinary lambda for it.
     */
    public interface AsyncNative {
        Object call(Object[] args, Object continuation);
    }

    public static void define(QuickJs js, String name, final Native handler) {
        js.defineBinding(name, new FunctionBinding<String>() {
            @Override
            public String invoke(Object[] args) {
                return handler.call(args);
            }
        });
    }

    public static void defineAsync(QuickJs js, String name, final AsyncNative handler) {
        js.defineBinding(name, new AsyncFunctionBinding<String>() {
            @Override
            public Object invoke(Object[] args, Continuation<? super String> continuation) {
                return handler.call(args, continuation);
            }
        });
    }

    public static Object evaluate(QuickJs js, String code, String filename, boolean asModule, Continuation<Object> continuation) {
        return js.evaluateInternal(code, filename, asModule, continuation);
    }
}
