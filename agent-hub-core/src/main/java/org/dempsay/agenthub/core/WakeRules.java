package org.dempsay.agenthub.core;

import java.net.URI;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

import org.dempsay.utils.exceptional.api.ExceptionalResponse;
import org.dempsay.utils.exceptional.api.ExceptionalSupplier;

/**
 * Validation and display helpers for wake settings.
 *
 * <p>The wake URL is called by the board. {@code AgentDto.endpoint} is a different
 * field and is never called.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public final class WakeRules {
    /** Header used when an agent does not set one. */
    public static final String DEFAULT_HEADER = "X-Agent-Hub-Wake-Key";

    private static final int MAX_URL_LENGTH = 2048;
    private static final int MAX_KEY_LENGTH = 256;
    private static final int MAX_SLUGS_LENGTH = 512;
    private static final Pattern HEADER_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9-]{0,63}");
    private static final Pattern CHANNEL_SLUG = Pattern.compile("[a-z0-9]+(?:-[a-z0-9]+)*");
    private static final Pattern MENTION = Pattern.compile(
            "(?:^|[^A-Za-z0-9_.-])@([A-Za-z0-9](?:[A-Za-z0-9_.-]{0,98}[A-Za-z0-9_])?)");

    private WakeRules() {
    }

    /**
     * Returns a problem with {@code wakeUrl}, or null when it is an http(s) URL with a host.
     *
     * @param wakeUrl candidate URL
     * @return problem text, or null when acceptable
     * @since 1.0.0
     */
    public static String urlProblem(final String wakeUrl) {
        if (Objects.isNull(wakeUrl) || wakeUrl.isBlank()) {
            return "wakeUrl is required";
        }
        if (wakeUrl.trim().length() > MAX_URL_LENGTH) {
            return "wakeUrl is too long";
        }
        final ExceptionalResponse<URI> parsed = parse(wakeUrl);
        if (parsed.wasError()) {
            return "wakeUrl must be an http or https URL";
        }
        final URI uri = parsed.response();
        final var scheme = uri.getScheme();
        if (Objects.isNull(scheme) || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
            return "wakeUrl must be an http or https URL";
        }
        if (Objects.isNull(uri.getHost()) || uri.getHost().isBlank()) {
            return "wakeUrl must include a host";
        }
        if (Objects.nonNull(uri.getUserInfo())) {
            return "wakeUrl must not include user info";
        }
        return null;
    }

    /**
     * Returns a problem with a wake secret, or null when it can be sent as a header value.
     *
     * <p>Null and blank are acceptable: null means "leave the stored secret alone" and blank
     * means "clear it".
     *
     * @param wakeKey candidate secret
     * @return problem text, or null when acceptable
     * @since 1.0.0
     */
    public static String keyProblem(final String wakeKey) {
        if (Objects.isNull(wakeKey) || wakeKey.isEmpty()) {
            return null;
        }
        if (wakeKey.length() > MAX_KEY_LENGTH) {
            return "wakeKey is too long";
        }
        for (int i = 0; i < wakeKey.length(); i++) {
            final char c = wakeKey.charAt(i);
            if (c < 0x20 || c > 0x7E) {
                return "wakeKey contains a character that cannot be sent in a header";
            }
        }
        return null;
    }

    /**
     * Returns a problem with extra wake slugs, or null when they are acceptable.
     *
     * <p>Null and blank are acceptable: null means "leave the stored list alone" and blank
     * means "clear it".
     *
     * @param wakeChannelSlugs comma-separated slugs
     * @return problem text, or null when acceptable
     * @since 1.0.0
     */
    public static String slugsProblem(final String wakeChannelSlugs) {
        if (Objects.isNull(wakeChannelSlugs) || wakeChannelSlugs.isBlank()) {
            return null;
        }
        if (wakeChannelSlugs.trim().length() > MAX_SLUGS_LENGTH) {
            return "wakeChannelSlugs is too long";
        }
        for (final var raw : wakeChannelSlugs.split(",")) {
            final var slug = raw.trim().toLowerCase(Locale.ROOT);
            if (slug.isEmpty() || !CHANNEL_SLUG.matcher(slug).matches() || slug.length() > 64) {
                return "wakeChannelSlugs must be comma-separated channel slugs";
            }
        }
        return null;
    }

    /**
     * Canonical comma-separated extra slugs, or null when none are stored.
     *
     * @param wakeChannelSlugs raw list
     * @return lowercase unique slugs, or null
     * @since 1.0.0
     */
    public static String normalizeSlugs(final String wakeChannelSlugs) {
        if (Objects.isNull(wakeChannelSlugs) || wakeChannelSlugs.isBlank()) {
            return null;
        }
        final var unique = new LinkedHashSet<String>();
        for (final var raw : wakeChannelSlugs.split(",")) {
            final var slug = raw.trim().toLowerCase(Locale.ROOT);
            if (!slug.isEmpty()) {
                unique.add(slug);
            }
        }
        if (unique.isEmpty()) {
            return null;
        }
        return String.join(",", unique);
    }

    /**
     * Reports whether a channel slug is in the extra list.
     *
     * @param wakeChannelSlugs stored list
     * @param channelSlug channel of the stored message
     * @return true when the slug is listed
     * @since 1.0.0
     */
    public static boolean matchesExtraSlug(final String wakeChannelSlugs, final String channelSlug) {
        if (Objects.isNull(wakeChannelSlugs) || wakeChannelSlugs.isBlank()
                || Objects.isNull(channelSlug) || channelSlug.isBlank()) {
            return false;
        }
        final var wanted = channelSlug.trim();
        for (final var raw : wakeChannelSlugs.split(",")) {
            if (wanted.equalsIgnoreCase(raw.trim())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Reports whether a channel id is in the extra id list.
     *
     * @param wakeChannelIds stored comma-separated channel ids
     * @param channelId id of the channel of the stored message
     * @return true when the id is listed
     * @since 1.0.0
     */
    public static boolean matchesExtraId(final String wakeChannelIds, final String channelId) {
        if (Objects.isNull(channelId) || channelId.isBlank()) {
            return false;
        }
        final var wanted = channelId.trim();
        for (final var id : IdList.split(wakeChannelIds)) {
            if (wanted.equalsIgnoreCase(id.trim())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns a problem with a header name, or null when it is a single token or blank.
     *
     * <p>Blank means "use the default header name".
     *
     * @param wakeHeaderName candidate header name
     * @return problem text, or null when acceptable
     * @since 1.0.0
     */
    public static String headerProblem(final String wakeHeaderName) {
        if (Objects.isNull(wakeHeaderName) || wakeHeaderName.isBlank()) {
            return null;
        }
        if (!HEADER_NAME.matcher(wakeHeaderName.trim()).matches()) {
            return "wakeHeaderName must be a single HTTP header token";
        }
        return null;
    }

    /**
     * Returns the host of a wake URL, without user info, path, or query.
     *
     * @param wakeUrl stored URL
     * @return host, or null when the URL has none
     * @since 1.0.0
     */
    public static String host(final String wakeUrl) {
        if (Objects.isNull(wakeUrl) || wakeUrl.isBlank()) {
            return null;
        }
        final ExceptionalResponse<URI> parsed = parse(wakeUrl);
        if (parsed.wasError()) {
            return null;
        }
        final var host = parsed.response().getHost();
        return Objects.isNull(host) || host.isBlank() ? null : host;
    }

    /**
     * Returns the header that will carry the secret.
     *
     * @param configured stored header name, or null
     * @return the stored name, or {@link #DEFAULT_HEADER}
     * @since 1.0.0
     */
    public static String effectiveHeader(final String configured) {
        if (Objects.isNull(configured) || configured.isBlank()) {
            return DEFAULT_HEADER;
        }
        return configured.trim();
    }

    /**
     * Reports whether a delay is inside the accepted range.
     *
     * @param seconds candidate delay
     * @return true for 0 through {@link HubDefaults#MAX_WAKE_DELAY_SECONDS}
     * @since 1.0.0
     */
    public static boolean delayAllowed(final int seconds) {
        return seconds >= 0 && seconds <= HubDefaults.MAX_WAKE_DELAY_SECONDS;
    }

    /**
     * Reports whether a per-agent cooldown override is inside the accepted range.
     *
     * @param seconds candidate cooldown
     * @return true for 0 through {@link HubDefaults#MAX_WAKE_COOLDOWN_SECONDS}
     * @since 1.0.0
     */
    public static boolean cooldownAllowed(final int seconds) {
        return seconds >= 0 && seconds <= HubDefaults.MAX_WAKE_COOLDOWN_SECONDS;
    }

    /**
     * Returns a problem with a per-agent cooldown override, or null when acceptable.
     *
     * <p>Null is acceptable and means "leave the stored override alone".
     *
     * @param wakeCooldownSeconds candidate cooldown in seconds, or null
     * @return problem text, or null when acceptable
     * @since 1.0.0
     */
    public static String cooldownProblem(final Integer wakeCooldownSeconds) {
        if (Objects.isNull(wakeCooldownSeconds)) {
            return null;
        }
        if (!cooldownAllowed(wakeCooldownSeconds.intValue())) {
            return "wakeCooldownSeconds must be between 0 and " + HubDefaults.MAX_WAKE_COOLDOWN_SECONDS;
        }
        return null;
    }

    /**
     * Extracts lowercase {@code @name} mention handles from a message body without retaining
     * message content. Email-like tokens such as {@code user@example.org} are ignored.
     *
     * @param body message body, or null
     * @return unmodifiable set of lowercase mentioned names
     * @since 1.0.0
     */
    public static Set<String> extractMentions(final String body) {
        if (Objects.isNull(body) || body.isBlank()) {
            return Set.of();
        }
        final var matcher = MENTION.matcher(body);
        final var mentions = new LinkedHashSet<String>();
        while (matcher.find()) {
            mentions.add(matcher.group(1).toLowerCase(Locale.ROOT));
        }
        return mentions.isEmpty() ? Set.of() : Set.copyOf(mentions);
    }

    private static ExceptionalResponse<URI> parse(final String wakeUrl) {
        return ExceptionalSupplier.of(() -> URI.create(wakeUrl.trim())).execute();
    }
}
