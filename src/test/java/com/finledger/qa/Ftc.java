package com.finledger.qa;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Tracks each independent adversarial test method against its Financial Test Contract (FTC) ID.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface Ftc {
    String id();
    String priority();
    String severity() default "CRITICAL";
}
