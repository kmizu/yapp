# YAPP

[![CI](https://github.com/kmizu/yapp/actions/workflows/ci.yml/badge.svg)](https://github.com/kmizu/yapp/actions/workflows/ci.yml)

YAPP generates Java packrat parsers from parsing expression grammars (PEGs).
It supports explicit cuts (`^`) for committing to an alternative. The [PASTE
2010 paper](http://ialab.cs.tsukuba.ac.jp/~mizusima/publications/paste513-mizushima.pdf)
describes the original cut optimizations.

## Generate a parser

Install JDK 21 and sbt 2. The build pins sbt 2.1.2 and Scala 3.9.0 LTS and runs
JavaCC automatically.

```sh
mkdir -p target/example
sbt "run example/ExpressionParser_NoComputation.ypp target/example"
```

This generates `target/example/ExpressionParser_NoComputation.java`. Add the
generated Java file and the YAPP JAR to your Java project. The generated parser
accepts a `String` or `Reader` in its constructor. Call `parse()` to start at
the first grammar rule. The result reports success or failure and, on success,
the consumed position and semantic value. A PEG rule may match only a prefix.
Add an end-of-input check in your grammar when the whole input must match.

## Automatic cut insertion

```sh
mkdir -p target/example
sbt "run --auto-cut-llstar example/LLStarCutParser.ypp target/example"
```

The LL(*)-style pass can distinguish alternatives after a shared prefix of
arbitrary length. The example reads one or more digits, then commits to the
first branch as soon as it matches `a` and before it checks for `!`. The CLI
reports the total cut count and generates `LLStarCutParser.java`. See the
[algorithm, its limits, and the other cut modes](docs/auto-cut.md).

Use `--auto-cut-failure` to prove an earlier cut by checking which inputs can
fall through after the proposed cut. In the failure-analysis example, both
alternatives require `!` after the same run of digits. The pass commits
after `a`, before scanning the digits.

```sh
sbt "run --auto-cut-failure example/FailureCutParser.ypp target/example"
```

## Development and CI

GitHub Actions validates pushes and pull requests with JDK 21. Run the same
build checks locally from the repository root.

```sh
sbt ';testFull;benchmark/compile;package;packageDoc'
```

`testFull` runs all tests, including differential checks of the generated
parsers. `benchmark/compile` generates and compiles the baseline, existing
FIRST/FOLLOW, manual, bounded-prefix, LL(*)-style, and failure-analysis variants for the Java,
XML, JSON, and ESLL grammars. `package` and `packageDoc` build the binary and
Scaladoc JARs. CI also invokes the CLI with the failure-analysis example and verifies the
generated Java file.

In the configured Codex Cloud environment, use `/workspace/.yapp-tools/sbt`
in place of `sbt`.

## Grammar experiments

Run the sample corpus with `sbt 'testOnly *GrammarCorpusTest'`. The suite
generates and compiles each grammar in four modes: baseline, bounded prefix,
LL(*)-style, and failure analysis. Every mode is checked against the expected
acceptance, consumed position and, where applicable, semantic value. The AST
examples return immutable tagged lists whose nested structure is compared
directly.

| Grammar | Cases | Coverage |
| --- | ---: | --- |
| [Arithmetic AST](example/ArithmeticAstParser.ypp) | 9 | Precedence, left associativity, grouping, multi-digit numbers, invalid operators |
| [Command AST](example/CommandAstParser.ypp) | 10 | Keyword fallback, quoted Unicode text and empty strings, malformed commands |
| [S-expression AST](example/SExpressionAstParser.ypp) | 9 | Empty and nested lists, 64 levels of nesting, mismatched delimiters |
| [CSV recognizer](example/CsvRecognizer.ypp) | 9 | Empty fields, escaped quotes, multiline fields, malformed quoting |
| [INI configuration](example/IniParser.ypp) | 8 | Ordered sections and settings, duplicate keys, comments, CRLF and final lines without a newline |
| [HTTP request line](example/HttpRequestLineParser.ypp) | 10 | HTTP/1.0 and HTTP/1.1, extension methods, origin-form targets, percent escapes and strict CRLF |
| [URL query](example/UrlQueryParser.ypp) | 8 | Ordered raw pairs, duplicate keys, missing and empty values, malformed percent escapes |
| [Imperative language AST](example/ImperativeAstParser.ypp) | 11 | Declarations, assignments, returns, nested control flow, precedence, comments, keyword boundaries |
| [SQL SELECT AST](example/SqlSelectAstParser.ypp) | 10 | Case-insensitive keywords, projection, Boolean filters and grouping, quoted strings, ordering and limits |
| [Existing expression example](example/ExpressionParser.ypp) | 7 | Numeric captures, computed values, incomplete expressions |
