package eu.wohlben.qits.events.control;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * One {@code ?attr=<key>=<value>} filter: a key and the values it accepts. A filter as the caller
 * wrote it accepts one value; {@link ProjectNames} widens a {@code projectid} filter to every name
 * of the project the value names (qits-2947), and the repository ORs the values of one filter while
 * it ANDs the filters.
 *
 * <p>Each value becomes the literal {@code "key":"value"}, lower-cased, closing quote included, with
 * {@code %}/{@code _}/{@code !} escaped — see {@link EventQuery} for why the fragment is exact.
 *
 * @param key the payload key, as the caller wrote it (trimmed)
 * @param values the accepted values, trimmed, in order, at least one
 */
public record AttrFilter(String key, List<String> values) {

  public AttrFilter {
    values = List.copyOf(values);
  }

  /** The filter a caller wrote: one key, one value. */
  public static AttrFilter of(String key, String value) {
    return new AttrFilter(key, List.of(value));
  }

  /** Whether this filter's key is {@code key}, compared the way the match compares: ignoring case. */
  public boolean isKey(String key) {
    return this.key.equalsIgnoreCase(key);
  }

  /** The value the caller wrote: the first one. */
  public String value() {
    return values.get(0);
  }

  /** This filter accepting {@code names} too, each once, the caller's value first. */
  public AttrFilter orAnyOf(Iterable<String> names) {
    Set<String> all = new LinkedHashSet<>(values);
    for (String name : names) {
      all.add(name);
    }
    return new AttrFilter(key, List.copyOf(all));
  }

  /** One {@code lower(payload) like} pattern per value: {@code %"key":"value"%}, escaped. */
  public List<String> patterns() {
    String escapedKey = escapeForLike(key);
    return values.stream()
        .map(value -> "%\"" + escapedKey + "\":\"" + escapeForLike(value) + "\"%")
        .distinct()
        .toList();
  }

  /**
   * Lower-cased, with {@code %}/{@code _}/{@code !} escaped so a caller's literal character is never
   * read as a LIKE wildcard.
   */
  static String escapeForLike(String raw) {
    return raw.toLowerCase(Locale.ROOT).replace("!", "!!").replace("%", "!%").replace("_", "!_");
  }
}
