package archfixtures.fieldreasons.api;

import jakarta.validation.Constraint;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import jakarta.validation.Payload;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.jspecify.annotations.Nullable;

/** Restrição própria, fora da tabela de motivos: recusa todo valor não nulo. */
@Constraint(validatedBy = OwnRule.RefusesEverything.class)
@Target({ElementType.FIELD, ElementType.TYPE, ElementType.PARAMETER})
@Retention(RetentionPolicy.RUNTIME)
public @interface OwnRule {

  String message() default "refused";

  Class<?>[] groups() default {};

  Class<? extends Payload>[] payload() default {};

  /** Recusa todo valor presente. */
  class RefusesEverything implements ConstraintValidator<OwnRule, Object> {

    @Override
    public boolean isValid(@Nullable Object value, ConstraintValidatorContext context) {
      return value == null;
    }
  }
}
