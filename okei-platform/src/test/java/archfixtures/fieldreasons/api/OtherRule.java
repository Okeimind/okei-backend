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

/** Segunda restrição própria, para o campo com dois motivos próprios. */
@Constraint(validatedBy = OtherRule.RefusesEverything.class)
@Target(ElementType.FIELD)
@Retention(RetentionPolicy.RUNTIME)
public @interface OtherRule {

  String message() default "refused";

  Class<?>[] groups() default {};

  Class<? extends Payload>[] payload() default {};

  /** Recusa todo valor presente. */
  class RefusesEverything implements ConstraintValidator<OtherRule, Object> {

    @Override
    public boolean isValid(@Nullable Object value, ConstraintValidatorContext context) {
      return value == null;
    }
  }
}
