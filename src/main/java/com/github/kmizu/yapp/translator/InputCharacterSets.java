package com.github.kmizu.yapp.translator;

import java.util.BitSet;

import com.github.kmizu.yapp.Ast.CharClass;

/** Character sets in the generated parser's UTF-16 input alphabet, excluding EOF. */
final class InputCharacterSets {
  static final BitSet ANY = new BitSet(Character.MAX_VALUE + 1);

  static {
    ANY.set(0, Character.MAX_VALUE + 1);
  }

  private InputCharacterSets() {
  }

  static BitSet of(char character) {
    BitSet set = new BitSet();
    set.set(character);
    return set;
  }

  static BitSet of(CharClass characterClass) {
    BitSet set = new BitSet();
    for (CharClass.Element element : characterClass.elements) {
      if (element instanceof CharClass.Range range) {
        set.set(range.start, range.end + 1);
      } else {
        set.set(((CharClass.Char) element).value);
      }
    }
    if (!characterClass.positive) set.flip(0, Character.MAX_VALUE + 1);
    return set;
  }
}
