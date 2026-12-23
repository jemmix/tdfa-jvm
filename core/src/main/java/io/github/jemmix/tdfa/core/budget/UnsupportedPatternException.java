package io.github.jemmix.tdfa.core.budget;

/**
 * Thrown for a syntactically valid pattern that this engine refuses to
 * compile <em>by design</em>: other regex libraries (java.util.regex, PCRE)
 * accept and run the pattern, but this engine's single flat-TDFA design
 * cannot reproduce the reference semantics for it, so compilation aborts
 * with this exception rather than silently returning different answers.
 *
 * <p>Two families land here:
 * <ul>
 *   <li>budget refusals — resource caps, via the subclass
 *       {@link PatternTooLargeException} (message family
 *       {@code pattern too large: ...});</li>
 *   <li>construct refusals — a cut whose resolution needs lookahead this
 *       engine does not build (the quantified {@code \X} compositions,
 *       whose truncated-exit race needs unbounded lookahead; message
 *       family {@code pattern unsupported: ...}).</li>
 * </ul>
 *
 * <p>Deliberately NOT a
 * {@link io.github.jemmix.tdfa.core.parser.PatternSyntaxException}: a
 * refused pattern is not malformed, and code that catches the syntax
 * exception must not accidentally swallow refusals (or vice versa).
 * Callers that want "this engine will not answer this pattern" as one
 * condition catch this type; callers that need to distinguish why catch
 * the subclass.
 */
public class UnsupportedPatternException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public UnsupportedPatternException(String message) {
        super(message);
    }
}
