package com.github.kmizu.yapp.translator;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.github.kmizu.yapp.Ast.Action;
import com.github.kmizu.yapp.Ast.AndPredicate;
import com.github.kmizu.yapp.Ast.CharClass;
import com.github.kmizu.yapp.Ast.Cut;
import com.github.kmizu.yapp.Ast.Empty;
import com.github.kmizu.yapp.Ast.Expression;
import com.github.kmizu.yapp.Ast.Fail;
import com.github.kmizu.yapp.Ast.Grammar;
import com.github.kmizu.yapp.Ast.N_Alternation;
import com.github.kmizu.yapp.Ast.N_Sequence;
import com.github.kmizu.yapp.Ast.NonTerminal;
import com.github.kmizu.yapp.Ast.NotPredicate;
import com.github.kmizu.yapp.Ast.Repetition;
import com.github.kmizu.yapp.Ast.Rule;
import com.github.kmizu.yapp.Ast.SetValueAction;
import com.github.kmizu.yapp.Ast.StringLiteral;
import com.github.kmizu.yapp.Ast.Wildcard;
import com.github.kmizu.yapp.Symbol;

/** Proves that consumed input rules out the rest of an ordered choice, using a symbolic NFA. */
public final class AutoCutInserterUsingLLStar extends AbstractGrammarExpander<Map<Symbol, Rule>> {
  private static final int MAX_STATES = 4096;
  private static final int MAX_PAIRS = 65536;
  private static final int MAX_TRANSITION_CHECKS = 500_000;
  private static final int MAX_RULE_DEPTH = 64;

  @Override
  public Grammar expand(Grammar grammar) {
    Map<Symbol, Rule> rules = new HashMap<>();
    for (Rule rule : grammar) rules.put(rule.name(), rule);
    return expand(grammar, rules);
  }

  @Override
  protected Expression visit(N_Alternation choice, Map<Symbol, Rule> rules) {
    List<Expression> rewritten = new ArrayList<>(choice.body().size());
    for (Expression alternative : choice) rewritten.add(accept(alternative, rules));

    // Analyze the original grammar so cuts added in nested choices do not hide paths here.
    int[] boundaries = cutBoundaries(choice, rules);
    for (int i = 0; i < boundaries.length; i++) {
      int boundary = boundaries[i];
      if (boundary > 0) {
        N_Sequence sequence = (N_Sequence) rewritten.get(i);
        List<Expression> parts = new ArrayList<>(sequence.body());
        parts.add(boundary, new Cut(parts.get(boundary).pos()));
        rewritten.set(i, new N_Sequence(sequence.pos(), parts));
      }
    }
    return new N_Alternation(choice.pos(), rewritten);
  }

  static int[] cutBoundaries(N_Alternation choice, Map<Symbol, Rule> rules) {
    return new Analysis(rules).cutBoundaries(choice);
  }

  private static final class State {
    final List<Transition> outgoing = new ArrayList<>();
    final List<State> predecessors = new ArrayList<>();
  }

  // A null character set is an epsilon transition. Character sets are read-only.
  private record Transition(State target, BitSet characters) {}
  private record StatePair(State left, State right) {}
  private record Call(State entry, State exit, int progress) {}
  private record Branch(List<Expression> parts, List<State> boundaries) {
    State entry() {
      return boundaries.getFirst();
    }
  }

  private static final class StateLimit extends RuntimeException {
    StateLimit() {
      super(null, null, false, false);
    }
  }

  private static final class Analysis {
    private final Map<Symbol, Rule> rules;
    private final Map<Symbol, Call> active = new HashMap<>();
    private final Map<Symbol, Boolean> consumingRules = new HashMap<>();
    private final Set<Symbol> checkingConsumption = new HashSet<>();
    private int stateCount;
    private int stateLimit = MAX_STATES;
    private int transitionChecks;
    private final State completed = state();
    // Reaching opaque may lead to an arbitrary effect or outcome, including on paths that fail.
    private final State opaque = state();

    Analysis(Map<Symbol, Rule> rules) {
      this.rules = rules;
    }

    int[] cutBoundaries(N_Alternation choice) {
      List<Expression> alternatives = choice.body();
      int[] cutIndices = new int[alternatives.size()];
      if (alternatives.size() < 2) return cutIndices;
      try {
        List<Branch> branches = new ArrayList<>(alternatives.size());
        int partsCount = 0;
        for (Expression alternative : alternatives) {
          List<Expression> parts = alternative instanceof N_Sequence sequence
              ? sequence.body() : List.of(alternative);
          List<State> boundaries = new ArrayList<>(parts.size() + 1);
          for (int i = 0; i < parts.size(); i++) boundaries.add(state());
          boundaries.add(completed);
          branches.add(new Branch(parts, boundaries));
          partsCount += parts.size();
        }

        State[] suffixes = new State[branches.size()];
        suffixes[branches.size() - 1] = branches.getLast().entry();
        for (int i = branches.size() - 2; i >= 0; i--) {
          suffixes[i] = state();
          connect(suffixes[i], branches.get(i).entry(), null);
          connect(suffixes[i], suffixes[i + 1], null);
        }

        // Reserve each top-level element a share: a complex suffix must not exhaust the
        // budget before the competing alternative's leading token has been modeled.
        int statesPerPart = partsCount == 0 ? 0 : (MAX_STATES - stateCount) / partsCount;
        for (Branch branch : branches) {
          int progress = 0;
          for (int j = 0; j < branch.parts().size(); j++) {
            Expression part = branch.parts().get(j);
            stateLimit = stateCount + statesPerPart;
            compile(part, branch.boundaries().get(j), branch.boundaries().get(j + 1), progress);
            if (consumes(part)) progress++;
          }
        }

        Set<State> laterLive = liveStates(completed);
        for (int i = 0; i < branches.size() - 1; i++) {
          Branch branch = branches.get(i);
          if (branch.parts().stream().anyMatch(Cut.class::isInstance)) continue;
          for (int j = 1; j < branch.boundaries().size() - 1; j++) {
            State boundary = branch.boundaries().get(j);
            Set<State> earlierLive = liveStates(boundary);
            if (earlierLive.contains(branch.entry())
                && !overlaps(branch.entry(), boundary, earlierLive, suffixes[i + 1], laterLive)) {
              cutIndices[i] = j;
              break;
            }
          }
        }
      } catch (StateLimit exceeded) {
        // Keep completed proofs. The decision never relies on a partial product search.
      }
      return cutIndices;
    }

    private void compileSequence(N_Sequence sequence, State from, State to, int progress) {
      if (sequence.body().isEmpty()) connect(from, to, null);
      for (int i = 0; i < sequence.body().size(); i++) {
        Expression part = sequence.body().get(i);
        boolean last = i == sequence.body().size() - 1;
        if (!last && stateCount >= stateLimit) {
          connect(from, opaque, null);
          return;
        }
        State exit = last ? to : state();
        compile(part, from, exit, progress);
        from = exit;
        if (consumes(part)) progress++;
      }
    }

    private void compile(Expression expression, State from, State to, int progress) {
      try {
        compileExpression(expression, from, to, progress);
      } catch (StateLimit exceeded) {
        connect(from, opaque, null);
      }
    }

    private void compileExpression(Expression expression, State from, State to, int progress) {
      switch (expression) {
        case Empty ignored -> connect(from, to, null);
        case Fail ignored -> { }
        case StringLiteral literal ->
          compileLiteral(literal.value(), from, literal.var() == null ? to : opaque);
        case CharClass characterClass ->
          connect(from, characterClass.var() == null ? to : opaque, InputCharacterSets.of(characterClass));
        case Wildcard wildcard ->
          connect(from, wildcard.var() == null ? to : opaque, InputCharacterSets.ANY);
        case NonTerminal ref -> compileRule(ref, from, to, progress);
        case N_Sequence sequence -> compileSequence(sequence, from, to, progress);
        case N_Alternation choice -> {
          for (Expression alternative : choice) compile(alternative, from, to, progress);
        }
        case Repetition repetition -> compileRepetition(repetition, from, to, progress);
        case NotPredicate predicate -> connect(from, pureLookahead(predicate.body()) ? to : opaque, null);
        case AndPredicate predicate -> connect(from, pureLookahead(predicate.body()) ? to : opaque, null);
        case Action action -> compile(action.body(), from, opaque, progress);
        case SetValueAction action -> compile(action.body(), from, opaque, progress);
        // Semantic predicates, cuts and unsupported nodes may run code or change PEG control flow.
        default -> connect(from, opaque, null);
      }
    }

    private void compileLiteral(String raw, State from, State to) {
      // The generated Java compiler interprets the escapes in AST string literals.
      String text;
      try {
        text = raw.translateEscapes();
      } catch (IllegalArgumentException invalidEscape) {
        connect(from, opaque, null);
        return;
      }
      if (text.isEmpty()) connect(from, to, null);
      for (int i = 0; i < text.length(); i++) {
        boolean last = i == text.length() - 1;
        State next = last ? to : stateCount >= stateLimit ? opaque : state();
        connect(from, next, InputCharacterSets.of(text.charAt(i)));
        if (!last && next == opaque) return;
        from = next;
      }
    }

    private void compileRepetition(Repetition repetition, State from, State to, int progress) {
      State entry = state();
      State exit = state();
      connect(from, entry, null);
      connect(from, to, null);
      compile(repetition.body(), entry, exit, progress);
      if (epsilonReaches(entry, exit)) {
        // A successful iteration without progress may keep the parser in the loop.
        connect(entry, opaque, null);
      }
      connect(exit, entry, null);
      connect(exit, to, null);
    }

    private static boolean epsilonReaches(State from, State to) {
      ArrayDeque<State> pending = new ArrayDeque<>(List.of(from));
      Set<State> seen = new HashSet<>();
      while (!pending.isEmpty()) {
        State state = pending.removeFirst();
        if (state == to) return true;
        if (seen.add(state)) {
          for (Transition edge : state.outgoing) {
            if (edge.characters() == null) pending.addLast(edge.target());
          }
        }
      }
      return false;
    }

    // Ignore the boolean result of finite, effect-free lookahead, but keep analyzing its suffix.
    private static boolean pureLookahead(Expression expression) {
      return switch (expression) {
        case StringLiteral literal -> literal.var() == null;
        case CharClass characterClass -> characterClass.var() == null;
        case Wildcard wildcard -> wildcard.var() == null;
        case Empty ignored -> true;
        case Fail ignored -> true;
        case N_Sequence sequence -> sequence.body().stream().allMatch(Analysis::pureLookahead);
        case N_Alternation choice -> choice.body().stream().allMatch(Analysis::pureLookahead);
        case NotPredicate predicate -> pureLookahead(predicate.body());
        case AndPredicate predicate -> pureLookahead(predicate.body());
        default -> false;
      };
    }

    private void compileRule(NonTerminal ref, State from, State to, int progress) {
      State exit = ref.var() == null ? to : opaque;
      Rule rule = rules.get(ref.name());
      Call call = active.get(ref.name());
      if (call != null) {
        // A consuming tail call with the same continuation can share this invocation's entry.
        connect(from, call.exit() == exit && progress > call.progress() ? call.entry() : opaque, null);
      } else if (rule == null || rule.code() != null || active.size() >= MAX_RULE_DEPTH) {
        connect(from, opaque, null);
      } else {
        State entry = state();
        connect(from, entry, null);
        active.put(ref.name(), new Call(entry, exit, progress));
        compile(rule.body(), entry, exit, progress);
        active.remove(ref.name());
      }
    }

    private boolean consumes(Expression expression) {
      return switch (expression) {
        case StringLiteral literal -> !literal.value().isEmpty();
        case CharClass ignored -> true;
        case Wildcard ignored -> true;
        case N_Sequence sequence -> sequence.body().stream().anyMatch(this::consumes);
        case N_Alternation choice -> choice.body().stream().allMatch(this::consumes);
        case NonTerminal ref -> ruleConsumes(ref.name());
        default -> false;
      };
    }

    private boolean ruleConsumes(Symbol name) {
      Boolean cached = consumingRules.get(name);
      if (cached != null) return cached;
      Rule rule = rules.get(name);
      if (rule == null || rule.code() != null || checkingConsumption.size() >= MAX_RULE_DEPTH
          || !checkingConsumption.add(name)) {
        return false;
      }
      boolean consumes = consumes(rule.body());
      checkingConsumption.remove(name);
      consumingRules.put(name, consumes);
      return consumes;
    }

    private State state() {
      if (stateCount >= stateLimit) throw new StateLimit();
      stateCount++;
      return new State();
    }

    private static void connect(State from, State to, BitSet characters) {
      if (characters == null || !characters.isEmpty()) {
        from.outgoing.add(new Transition(to, characters));
        to.predecessors.add(from);
      }
    }

    private Set<State> liveStates(State end) {
      Set<State> live = new HashSet<>();
      ArrayDeque<State> pending = new ArrayDeque<>(List.of(end, opaque));
      while (!pending.isEmpty()) {
        State state = pending.removeFirst();
        if (live.add(state)) pending.addAll(state.predecessors);
      }
      return live;
    }

    private boolean overlaps(State earlier, State boundary, Set<State> earlierLive, State later, Set<State> laterLive) {
      Set<StatePair> seen = new HashSet<>();
      ArrayDeque<StatePair> pending = new ArrayDeque<>();
      enqueue(earlier, later, earlierLive, laterLive, seen, pending);
      while (!pending.isEmpty()) {
        StatePair pair = pending.removeFirst();
        State left = pair.left();
        State right = pair.right();

        // One prefix may end first. Both states can still reach acceptance on this input prefix.
        if (left == boundary || left == opaque || right == completed || right == opaque) return true;
        for (Transition edge : left.outgoing) {
          if (edge.characters() == null) {
            enqueue(edge.target(), right, earlierLive, laterLive, seen, pending);
          } else {
            for (Transition other : right.outgoing) {
              if (++transitionChecks > MAX_TRANSITION_CHECKS) throw new StateLimit();
              if (other.characters() != null && edge.characters().intersects(other.characters())) {
                enqueue(edge.target(), other.target(), earlierLive, laterLive, seen, pending);
              }
            }
          }
        }
        for (Transition edge : right.outgoing) {
          if (edge.characters() == null) {
            enqueue(left, edge.target(), earlierLive, laterLive, seen, pending);
          }
        }
      }
      return false;
    }

    private static void enqueue(State left, State right, Set<State> earlierLive, Set<State> laterLive,
        Set<StatePair> seen, ArrayDeque<StatePair> pending) {
      if (earlierLive.contains(left) && laterLive.contains(right)) {
        StatePair pair = new StatePair(left, right);
        if (seen.add(pair)) {
          if (seen.size() > MAX_PAIRS) throw new StateLimit();
          pending.addLast(pair);
        }
      }
    }
  }
}
