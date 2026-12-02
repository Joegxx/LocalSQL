package io.github.joegxx.localsql.rewrite;

import io.github.joegxx.localsql.ir.expression.BinaryExpression;
import io.github.joegxx.localsql.ir.expression.Expression;
import io.github.joegxx.localsql.ir.expression.FunctionCall;
import io.github.joegxx.localsql.ir.expression.Literal;
import io.github.joegxx.localsql.ir.expression.UnaryExpression;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CustomFunctionRulesTest {

    @Test
    void compilesTemplateAndSubstitutesArguments() {
        CustomFunctionRules rules = CustomFunctionRules.compile(
                Map.of(), Map.of("next_friday", "date_add({0}, 7)"));
        FunctionCall call = new FunctionCall("next_friday", List.of(Literal.ofString("2020-03-05")));
        Expression applied = rules.apply(call, call.arguments());
        assertTrue(applied instanceof FunctionCall, applied.toString());
        FunctionCall f = (FunctionCall) applied;
        assertEquals("date_add", f.name());
        assertEquals(2, f.arguments().size());
        assertEquals(Literal.ofString("2020-03-05"), f.arguments().get(0));
        assertEquals(Literal.ofInt(7), f.arguments().get(1));
    }

    @Test
    void compilesArithmeticAndNestedCalls() {
        CustomFunctionRules rules = CustomFunctionRules.compile(
                Map.of(), Map.of("combine", "upper(concat({1}, {0}))"));
        FunctionCall call = new FunctionCall("combine", List.of(Literal.ofString("a"), Literal.ofString("b")));
        Expression applied = rules.apply(call, call.arguments());
        FunctionCall upper = (FunctionCall) applied;
        assertEquals("upper", upper.name());
        FunctionCall concat = (FunctionCall) upper.arguments().get(0);
        assertEquals("concat", concat.name());
        assertEquals(Literal.ofString("b"), concat.arguments().get(0));
        assertEquals(Literal.ofString("a"), concat.arguments().get(1));
    }

    @Test
    void compilesBinaryOperatorsWithPrecedence() {
        CustomFunctionRules rules = CustomFunctionRules.compile(
                Map.of(), Map.of("shifted", "({0} + {1}) * 2"));
        FunctionCall call = new FunctionCall("shifted", List.of(Literal.ofInt(1), Literal.ofInt(2)));
        Expression applied = rules.apply(call, call.arguments());
        assertTrue(applied instanceof BinaryExpression, applied.toString());
        assertEquals(BinaryExpression.Op.MUL, ((BinaryExpression) applied).op());
    }

    @Test
    void rejectsRawSqlSyntax() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> CustomFunctionRules.compile(Map.of(),
                        Map.of("bad", "CASE WHEN {0} THEN 1 ELSE 0 END")));
        assertTrue(ex.getMessage().contains("cannot be compiled"), ex.getMessage());
    }

    @Test
    void rejectsMissingTemplateArgument() {
        CustomFunctionRules rules = CustomFunctionRules.compile(
                Map.of(), Map.of("two_args", "concat({0}, {1})"));
        FunctionCall call = new FunctionCall("two_args", List.of(Literal.ofString("a")));
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> rules.apply(call, call.arguments()));
        assertTrue(ex.getMessage().contains("references argument {1}"), ex.getMessage());
    }

    @Test
    void renameKeepsSingleConversionOwner() {
        CustomFunctionRules rules = CustomFunctionRules.compile(Map.of("instr", "my_instr"), Map.of());
        FunctionCall call = new FunctionCall("instr", List.of(Literal.ofString("a"), Literal.ofString("b")));
        Expression applied = rules.apply(call, call.arguments());
        assertEquals("my_instr", ((FunctionCall) applied).name());
    }

    @Test
    void unaryMinusAppliesToSubstitutedArgument() {
        CustomFunctionRules rules = CustomFunctionRules.compile(
                Map.of(), Map.of("minus", "-{0}"));
        FunctionCall call = new FunctionCall("minus", List.of(Literal.ofInt(3)));
        Expression applied = rules.apply(call, call.arguments());
        UnaryExpression unary = (UnaryExpression) applied;
        assertEquals(UnaryExpression.Op.NEG, unary.op());
        assertEquals(Literal.ofInt(3), unary.child());
        assertEquals(Literal.ofInt(-3), FunctionTemplateCompiler.compile("-3", "minus"));
    }

    @Test
    void templateRejectsWindowAndDistinctCalls() {
        CustomFunctionRules rules = CustomFunctionRules.compile(
                Map.of(), Map.of("tmpl", "abs({0})"));
        FunctionCall distinct = new FunctionCall("tmpl", List.of(Literal.ofInt(1)), true);
        assertThrows(IllegalArgumentException.class, () -> rules.apply(distinct, distinct.arguments()));
    }
}
