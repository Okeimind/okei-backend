package io.github.okeimind.api.error;

import com.tngtech.archunit.core.domain.JavaClasses;
import jakarta.validation.Validator;
import jakarta.validation.metadata.CascadableDescriptor;
import jakarta.validation.metadata.ConstraintDescriptor;
import jakarta.validation.metadata.ContainerDescriptor;
import jakarta.validation.metadata.ContainerElementTypeDescriptor;
import jakarta.validation.metadata.ElementDescriptor;
import jakarta.validation.metadata.MethodDescriptor;
import jakarta.validation.metadata.ParameterDescriptor;
import jakarta.validation.metadata.PropertyDescriptor;
import java.lang.annotation.Annotation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;
import org.springframework.core.MethodParameter;
import org.springframework.core.ResolvableType;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.stereotype.Controller;
import org.springframework.util.ReflectionUtils;
import org.springframework.validation.annotation.Validated;

/**
 * Percorre as restrições que os métodos de controller alcançam, pelos metadados da Bean Validation:
 * as do parâmetro, as do corpo com {@code @Valid} ou {@code @Validated} e as dos objetos e
 * elementos de lista ou mapa validados por dentro. Guarda as classes que visitou e as restrições
 * que o predicado não cobre.
 */
final class FieldConstraintScan {

  private final Validator validator;
  private final Predicate<Class<? extends Annotation>> covered;
  private final Set<String> visited = new TreeSet<>();
  private final List<String> uncovered = new ArrayList<>();

  private FieldConstraintScan(Validator validator, Predicate<Class<? extends Annotation>> covered) {
    this.validator = validator;
    this.covered = covered;
  }

  static FieldConstraintScan of(
      JavaClasses classes, Validator validator, Predicate<Class<? extends Annotation>> covered) {
    FieldConstraintScan scan = new FieldConstraintScan(validator, covered);
    classes.stream()
        .map(type -> type.reflect())
        .filter(type -> AnnotatedElementUtils.hasAnnotation(type, Controller.class))
        .forEach(scan::controller);
    return scan;
  }

  /** Controllers e DTOs visitados. */
  Set<String> visited() {
    return visited;
  }

  /** Restrições fora da tabela, com o lugar de cada uma. */
  List<String> uncovered() {
    return uncovered;
  }

  private void controller(Class<?> controller) {
    visited.add(controller.getName());
    for (Method method : ReflectionUtils.getUniqueDeclaredMethods(controller)) {
      MethodDescriptor descriptor =
          validator
              .getConstraintsForClass(controller)
              .getConstraintsForMethod(method.getName(), method.getParameterTypes());
      if (descriptor != null) {
        for (ParameterDescriptor parameter : descriptor.getParameterDescriptors()) {
          walk(
              controller.getName() + "." + method.getName() + " parameter " + parameter.getIndex(),
              parameter,
              ResolvableType.forMethodParameter(new MethodParameter(method, parameter.getIndex())));
        }
      }
      for (int index = 0; index < method.getParameterCount(); index++) {
        if (AnnotatedElementUtils.isAnnotated(method.getParameters()[index], Validated.class)) {
          beansOf(ResolvableType.forMethodParameter(new MethodParameter(method, index)));
        }
      }
    }
  }

  private <T extends ElementDescriptor & CascadableDescriptor & ContainerDescriptor> void walk(
      String place, T element, ResolvableType type) {
    constraints(place, element);
    if (element.isCascaded()) {
      beansOf(type);
    }
    for (ContainerElementTypeDescriptor content : element.getConstrainedContainerElementTypes()) {
      walk(place + " element", content, type.getGeneric(content.getTypeArgumentIndex()));
    }
  }

  /** O próprio tipo e, para lista, mapa ou array, os tipos de dentro. */
  private void beansOf(ResolvableType type) {
    if (type.isArray()) {
      beansOf(type.getComponentType());
      return;
    }
    if (type.hasGenerics()) {
      for (ResolvableType generic : type.getGenerics()) {
        beansOf(generic);
      }
    }
    Class<?> bean = type.resolve();
    if (bean == null || bean.getName().startsWith("java.") || !visited.add(bean.getName())) {
      return;
    }
    constraints(bean.getName(), validator.getConstraintsForClass(bean));
    for (PropertyDescriptor property :
        validator.getConstraintsForClass(bean).getConstrainedProperties()) {
      Field field = ReflectionUtils.findField(bean, property.getPropertyName());
      walk(
          bean.getName() + "." + property.getPropertyName(),
          property,
          field == null
              ? ResolvableType.forClass(property.getElementClass())
              : ResolvableType.forField(field, type));
    }
  }

  private void constraints(String place, ElementDescriptor element) {
    element.getConstraintDescriptors().forEach(constraint -> check(place, constraint));
  }

  /** Numa composta sem validador próprio, quem recusa o valor são as restrições de dentro. */
  private void check(String place, ConstraintDescriptor<?> constraint) {
    Class<? extends Annotation> type = constraint.getAnnotation().annotationType();
    if (covered.test(type)) {
      return;
    }
    if (constraint.getConstraintValidatorClasses().isEmpty()
        && !constraint.isReportAsSingleViolation()
        && !constraint.getComposingConstraints().isEmpty()) {
      constraint.getComposingConstraints().forEach(inner -> check(place, inner));
      return;
    }
    uncovered.add(place + " uses @" + type.getName());
  }
}
