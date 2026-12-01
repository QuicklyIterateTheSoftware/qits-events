package eu.wohlben.qits.events.control;

import eu.wohlben.qits.events.persistence.EventRepository;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * <b>A project is found by any of its names</b> (epic qits-2909, qits-2947): {@code
 * attr=projectid=<v>} matches the events that name the project {@code v} names, whether they carry
 * its slug — what publishers write from qits-2909 on — or its UUID, what every older event and every
 * publisher not moved yet carries. The stored payloads are never rewritten; only the filter widens.
 *
 * <p><b>The names come from the log itself.</b> qits-projects publishes {@code ProjectChanged} with
 * the project's {@code projectId} and {@code slug} whenever a project is created or changed, so the
 * store needs no client, no pact and no call out to learn them — a dependency of the bus on one of
 * its own publishers would be a cycle at boot. A project the log holds no {@code ProjectChanged} for
 * is matched by the literal value alone, exactly as before.
 *
 * <p>Every slug a project has ever had counts as one of its names, so a renamed project keeps its
 * older events. A value naming no project, or a filter on any other key, is left as it is.
 *
 * <p><b>This reads two keys out of a payload</b>, which the store otherwise never does. It reads
 * them by the same canonical-JSON shape {@code ?attr=} already leans on ({@code "key":"value"},
 * string-valued), only from {@code ProjectChanged}, and never touches the stored bytes.
 */
@ApplicationScoped
public class ProjectNames {

  /** The attribute key a project filter uses, compared ignoring case. */
  static final String PROJECT_KEY = "projectid";

  private static final Pattern PROJECT_ID = Pattern.compile("\"projectId\":\"([^\"\\\\]+)\"");
  private static final Pattern SLUG = Pattern.compile("\"slug\":\"([^\"\\\\]+)\"");

  @Inject EventRepository eventRepository;

  /** {@code query} with each {@code projectid} filter accepting every name of its project. */
  public EventQuery widen(EventQuery query) {
    if (query.attrFilters().stream().noneMatch(filter -> filter.isKey(PROJECT_KEY))) {
      return query;
    }
    List<AttrFilter> widened = new ArrayList<>();
    for (AttrFilter filter : query.attrFilters()) {
      widened.add(filter.isKey(PROJECT_KEY) ? filter.orAnyOf(namesOf(filter.value())) : filter);
    }
    return query.withAttrFilters(widened);
  }

  /**
   * Every name of the project {@code value} names — its UUID and each slug it has had — or none
   * when the log knows no such project. Lower-cased, as the match compares.
   */
  Set<String> namesOf(String value) {
    String wanted = value.toLowerCase(Locale.ROOT);
    Set<String> ids = new LinkedHashSet<>();
    for (String payload :
        eventRepository.projectChangedPayloadsMatching(
            List.of(
                AttrFilter.of("projectId", wanted).patterns().get(0),
                AttrFilter.of("slug", wanted).patterns().get(0)))) {
      String id = first(PROJECT_ID, payload);
      if (id != null && (wanted.equals(id) || wanted.equals(first(SLUG, payload)))) {
        ids.add(id);
      }
    }
    if (ids.isEmpty()) {
      return Set.of();
    }
    Set<String> names = new LinkedHashSet<>(ids);
    List<String> byId =
        ids.stream().map(id -> AttrFilter.of("projectId", id).patterns().get(0)).toList();
    for (String payload : eventRepository.projectChangedPayloadsMatching(byId)) {
      String id = first(PROJECT_ID, payload);
      String slug = first(SLUG, payload);
      if (id != null && ids.contains(id) && slug != null) {
        names.add(slug);
      }
    }
    return names;
  }

  private static String first(Pattern key, String payload) {
    Matcher matcher = key.matcher(payload);
    return matcher.find() ? matcher.group(1).toLowerCase(Locale.ROOT) : null;
  }
}
