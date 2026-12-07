package com.github.kmizu.yapp.translator;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.github.kmizu.yapp.Ast.*;
import com.github.kmizu.yapp.Symbol;

/** Inserts a cut when no input can both fail after the cut and benefit from a later alternative. */
public final class AutoCutInserterUsingFailure extends AbstractGrammarExpander<Map<Symbol, Rule>> {
  @Override
  public Grammar expand(Grammar grammar) {
    Map<Symbol, Rule> rules = new HashMap<>();
    for (Rule rule : grammar) rules.put(rule.name(), rule);
    return expand(grammar, rules);
  }

  @Override
  protected Expression visit(N_Alternation choice, Map<Symbol, Rule> rules) {
    List<Expression> result = new ArrayList<>(choice.body().size());
    int[] prefixCuts = AutoCutInserterUsingLLStar.cutBoundaries(choice, rules);
    for (int i = 0; i < choice.body().size(); i++) {
      Expression original = choice.body().get(i);
      Expression rewritten = accept(original, rules);
      if (i + 1 < choice.body().size() && original instanceof N_Sequence sequence
          && sequence.body().stream().noneMatch(Cut.class::isInstance)) {
        int prefixCut = prefixCuts[i];
        int exclusiveLimit = prefixCut > 0 ? prefixCut : sequence.body().size();
        int earlierCut = exclusiveLimit > 1
            ? cutIndex(sequence, exclusiveLimit, choice.body().subList(i + 1, choice.body().size()), rules)
            : -1;
        int index = earlierCut > 0 ? earlierCut : prefixCut;
        if (index > 0) {
          List<Expression> parts = new ArrayList<>(((N_Sequence) rewritten).body());
          parts.add(index, new Cut(parts.get(index).pos()));
          rewritten = new N_Sequence(sequence.pos(), parts);
        }
      }
      result.add(rewritten);
    }
    return new N_Alternation(choice.pos(), result);
  }

  private static int cutIndex(N_Sequence sequence, int exclusiveLimit,
      List<Expression> later, Map<Symbol, Rule> rules) {
    try {
      Proof proof = new Proof(rules);
      if (!proof.inspect(sequence).supported()) return -1;

      int relevant = Proof.FALSE;
      for (Expression alternative : later) {
        relevant = proof.or(relevant, proof.observable(alternative, Proof.TRUE));
      }
      List<Expression> parts = sequence.body();
      int[] conflicts = new int[exclusiveLimit - 1];
      for (int i = 1; i < exclusiveLimit; i++) {
        int failure = proof.not(proof.sequence(parts.subList(i, parts.size()), Proof.TRUE));
        int reachesFailure = proof.sequence(parts.subList(0, i), failure);
        conflicts[i - 1] = proof.and(reachesFailure, relevant);
      }
      return proof.firstEmpty(conflicts);
    } catch (AnalysisLimit limit) {
      return -1;
    }
  }

  private record Properties(boolean supported, boolean consumes) {
    static final Properties UNKNOWN = new Properties(false, false);
    static final Properties EMPTY = new Properties(true, false);
    static final Properties CONSUMING = new Properties(true, true);
  }

  private enum Operation { FALSE, TRUE, AND, OR, NOT, CHARACTER, ALIAS }
  private record Gate(Operation operation, int left, int right, BitSet characters) {}
  private record Query(Expression expression, int continuation) {}

  private static final class AnalysisLimit extends RuntimeException {
    AnalysisLimit() {
      super(null, null, false, false);
    }
  }

  private static final class Proof {
    static final int FALSE = 0;
    static final int TRUE = 1;
    private static final int MAX_GATES = 4096;
    private static final int MAX_STATES = 4096;
    private static final int MAX_GATE_EVALUATIONS = 2_000_000;
    private static final int MAX_RULE_DEPTH = 64;

    private final Map<Symbol, Rule> rules;
    private final Set<Symbol> active = new HashSet<>();
    private final Map<Expression, Properties> properties = new IdentityHashMap<>();
    private final Map<Query, Integer> queries = new HashMap<>();
    private final Map<Gate, Integer> interned = new HashMap<>();
    private final List<Gate> gates = new ArrayList<>(List.of(
        new Gate(Operation.FALSE, 0, 0, null), new Gate(Operation.TRUE, 0, 0, null)));

    Proof(Map<Symbol, Rule> rules) {
      this.rules = rules;
    }

    Properties inspect(Expression expression) {
      Properties cached = properties.get(expression);
      if (cached != null) return cached;
      Properties result = switch (expression) {
        case StringLiteral literal -> literal.var() != null ? Properties.UNKNOWN
            : literal.value().isEmpty() ? Properties.EMPTY : Properties.CONSUMING;
        case CharClass chars -> chars.var() == null ? Properties.CONSUMING : Properties.UNKNOWN;
        case Wildcard any -> any.var() == null ? Properties.CONSUMING : Properties.UNKNOWN;
        case Empty ignored -> Properties.EMPTY;
        case Fail ignored -> Properties.CONSUMING; // No successful empty evaluation exists.
        case N_Sequence sequence -> inspectParts(sequence.body(), false);
        case N_Alternation choice -> inspectParts(choice.body(), true);
        case NotPredicate predicate -> zeroWidth(predicate.body());
        case AndPredicate predicate -> zeroWidth(predicate.body());
        case Repetition repetition -> inspect(repetition.body()).consumes() ? Properties.EMPTY : Properties.UNKNOWN;
        case NonTerminal reference -> inspectRule(reference);
        default -> Properties.UNKNOWN;
      };
      properties.put(expression, result);
      return result;
    }

    private Properties zeroWidth(Expression body) {
      return inspect(body).supported() ? Properties.EMPTY : Properties.UNKNOWN;
    }

    private Properties inspectParts(List<Expression> parts, boolean choice) {
      boolean consumes = choice;
      for (Expression part : parts) {
        Properties info = inspect(part);
        if (!info.supported()) return Properties.UNKNOWN;
        consumes = choice ? consumes && info.consumes() : consumes || info.consumes();
      }
      return new Properties(true, consumes);
    }

    private Properties inspectRule(NonTerminal reference) {
      Rule rule = rules.get(reference.name());
      if (reference.var() != null || rule == null || rule.code() != null
          || active.size() >= MAX_RULE_DEPTH || !active.add(reference.name())) return Properties.UNKNOWN;
      try {
        return inspect(rule.body());
      } finally {
        active.remove(reference.name());
      }
    }

    // May succeed and satisfy continuation, or may reach an opaque operation first.
    int observable(Expression expression, int continuation) {
      if (inspect(expression).supported()) return success(expression, continuation);
      return switch (expression) {
        case N_Sequence sequence -> {
          int suffix = continuation;
          for (Expression part : sequence.body().reversed()) suffix = observable(part, suffix);
          yield suffix;
        }
        case N_Alternation choice -> {
          int alternatives = FALSE;
          for (Expression branch : choice) {
            alternatives = or(alternatives, observable(branch, continuation));
            if (alternatives == TRUE) break;
          }
          yield alternatives;
        }
        case Action action -> observable(action.body(), TRUE);
        case SetValueAction action -> observable(action.body(), TRUE);
        default -> TRUE;
      };
    }

    int sequence(List<Expression> parts, int continuation) {
      for (Expression part : parts.reversed()) continuation = success(part, continuation);
      return continuation;
    }

    private int success(Expression expression, int continuation) {
      if (continuation == FALSE) return FALSE;
      Query query = new Query(expression, continuation);
      Integer cached = queries.get(query);
      if (cached != null) return cached;
      int result = switch (expression) {
        case Empty ignored -> continuation;
        case Fail ignored -> FALSE;
        case StringLiteral literal -> literal(literal.value(), continuation);
        case CharClass chars -> character(InputCharacterSets.of(chars), continuation);
        case Wildcard ignored -> character(InputCharacterSets.ANY, continuation);
        case N_Sequence sequence -> sequence(sequence.body(), continuation);
        case N_Alternation choice -> choice(choice, continuation);
        case NonTerminal reference -> success(rules.get(reference.name()).body(), continuation);
        case NotPredicate predicate -> and(not(success(predicate.body(), TRUE)), continuation);
        case AndPredicate predicate -> and(success(predicate.body(), TRUE), continuation);
        case Repetition repetition -> repeat(repetition.body(), continuation);
        default -> throw new AnalysisLimit();
      };
      queries.put(query, result);
      return result;
    }

    private int choice(N_Alternation choice, int continuation) {
      int alternative = FALSE;
      for (Expression branch : choice.body().reversed()) {
        alternative = or(success(branch, continuation), and(not(success(branch, TRUE)), alternative));
      }
      return alternative;
    }

    private int repeat(Expression body, int continuation) {
      // The recursive edge crosses a consuming transition on every successful iteration.
      int loop = add(null);
      int step = success(body, loop);
      int done = and(not(success(body, TRUE)), continuation);
      gates.set(loop, new Gate(Operation.ALIAS, or(step, done), 0, null));
      return loop;
    }

    private int literal(String raw, int continuation) {
      String decoded;
      try {
        decoded = raw.translateEscapes();
      } catch (IllegalArgumentException invalidEscape) {
        throw new AnalysisLimit();
      }
      for (int i = decoded.length() - 1; i >= 0; i--) {
        continuation = character(InputCharacterSets.of(decoded.charAt(i)), continuation);
      }
      return continuation;
    }

    private int character(BitSet set, int next) {
      return set.isEmpty() || next == FALSE ? FALSE : gate(Operation.CHARACTER, next, 0, set);
    }

    int and(int left, int right) {
      if (left == FALSE || right == FALSE) return FALSE;
      if (left == TRUE || left == right) return right;
      if (right == TRUE) return left;
      return gate(Operation.AND, Math.min(left, right), Math.max(left, right), null);
    }

    int or(int left, int right) {
      if (left == TRUE || right == TRUE) return TRUE;
      if (left == FALSE || left == right) return right;
      if (right == FALSE) return left;
      return gate(Operation.OR, Math.min(left, right), Math.max(left, right), null);
    }

    int not(int operand) {
      if (operand <= TRUE) return TRUE - operand;
      Gate known = gates.get(operand);
      if (known != null && known.operation() == Operation.NOT) return known.left();
      return gate(Operation.NOT, operand, 0, null);
    }

    private int gate(Operation operation, int left, int right, BitSet chars) {
      Gate gate = new Gate(operation, left, right, chars);
      return interned.computeIfAbsent(gate, this::add);
    }

    private int add(Gate gate) {
      if (gates.size() >= MAX_GATES) throw new AnalysisLimit();
      int index = gates.size();
      gates.add(gate);
      return index;
    }

    int firstEmpty(int[] conflicts) {
      if (conflicts.length == 0) return -1;
      if (conflicts[0] == FALSE) return 1;
      int[] order = evaluationOrder();
      List<Integer> alphabet = alphabet();
      BitSet atEnd = evaluate(order, -1, new BitSet());
      ArrayDeque<BitSet> pending = new ArrayDeque<>(List.of(atEnd));
      Set<BitSet> seen = new HashSet<>(pending);
      BitSet witnesses = new BitSet(conflicts.length);
      int work = gates.size();
      while (!pending.isEmpty()) {
        BitSet suffix = pending.removeFirst();
        for (int i = 0; i < conflicts.length; i++) {
          if (suffix.get(conflicts[i])) witnesses.set(i);
        }
        if (witnesses.cardinality() == conflicts.length) return -1;
        for (int letter : alphabet) {
          work += gates.size();
          if (work > MAX_GATE_EVALUATIONS) throw new AnalysisLimit();
          BitSet prefixed = evaluate(order, letter, suffix);
          if (seen.add(prefixed)) {
            if (seen.size() > MAX_STATES) throw new AnalysisLimit();
            pending.addLast(prefixed);
          }
        }
      }
      int first = witnesses.nextClearBit(0);
      return first < conflicts.length ? first + 1 : -1;
    }

    private List<Integer> alphabet() {
      List<BitSet> classes = new ArrayList<>(List.of(InputCharacterSets.ANY));
      Set<BitSet> labels = new HashSet<>();
      for (Gate gate : gates) {
        if (gate.operation() != Operation.CHARACTER || !labels.add(gate.characters())) continue;
        for (int i = classes.size() - 1; i >= 0; i--) {
          BitSet old = classes.get(i);
          if (!old.intersects(gate.characters())) continue;
          BitSet outside = (BitSet) old.clone();
          outside.andNot(gate.characters());
          if (outside.isEmpty()) continue;
          BitSet inside = (BitSet) old.clone();
          inside.and(gate.characters());
          classes.set(i, inside);
          classes.add(outside);
          if (classes.size() > 256) throw new AnalysisLimit();
        }
      }
      return classes.stream().map(set -> set.nextSetBit(0)).toList();
    }

    private int[] evaluationOrder() {
      // Only same-position edges constrain this topological order. CHARACTER reads the next position.
      List<List<Integer>> users = new ArrayList<>(gates.size());
      for (int i = 0; i < gates.size(); i++) users.add(new ArrayList<>());
      int[] dependencies = new int[gates.size()];
      ArrayDeque<Integer> ready = new ArrayDeque<>();
      for (int i = 0; i < gates.size(); i++) {
        Gate gate = gates.get(i);
        switch (gate.operation()) {
          case AND, OR -> {
            users.get(gate.left()).add(i);
            users.get(gate.right()).add(i);
            dependencies[i] = 2;
          }
          case NOT, ALIAS -> {
            users.get(gate.left()).add(i);
            dependencies[i] = 1;
          }
          default -> ready.addLast(i);
        }
      }
      int[] order = new int[gates.size()];
      int count = 0;
      while (!ready.isEmpty()) {
        int gate = ready.removeFirst();
        order[count++] = gate;
        for (int user : users.get(gate)) {
          if (--dependencies[user] == 0) ready.addLast(user);
        }
      }
      if (count != order.length) throw new AnalysisLimit();
      return order;
    }

    private BitSet evaluate(int[] order, int letter, BitSet next) {
      BitSet current = new BitSet(gates.size());
      for (int index : order) {
        Gate gate = gates.get(index);
        boolean value = switch (gate.operation()) {
          case FALSE -> false;
          case TRUE -> true;
          case AND -> current.get(gate.left()) && current.get(gate.right());
          case OR -> current.get(gate.left()) || current.get(gate.right());
          case NOT -> !current.get(gate.left());
          case ALIAS -> current.get(gate.left());
          case CHARACTER -> letter >= 0 && gate.characters().get(letter) && next.get(gate.left());
        };
        if (value) current.set(index);
      }
      return current;
    }
  }
}
