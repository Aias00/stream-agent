package org.streamagent.sdk.v1;

import java.util.List;
import java.util.regex.Pattern;

/** Method/path/body/key policy for the published platform APIs only. */
final class PlatformRoutes {
  private PlatformRoutes() {}

  private record Route(String method, Pattern path, boolean body, boolean key) {}

  private static final List<Route> ROUTES =
      List.of(
          new Route("POST", Pattern.compile("/api/v1/context\\-resources"), true, true),
          new Route(
              "GET",
              Pattern.compile(
                  "/api/v1/context\\-resources/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}"),
              false,
              false),
          new Route(
              "GET",
              Pattern.compile(
                  "/api/v1/context\\-resources/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/content"),
              false,
              false),
          new Route(
              "POST",
              Pattern.compile(
                  "/api/v1/context\\-resources/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/release"),
              false,
              false),
          new Route(
              "DELETE",
              Pattern.compile(
                  "/api/v1/context\\-resources/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}"),
              false,
              false),
          new Route(
              "DELETE",
              Pattern.compile(
                  "/api/v1/context\\-resources/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/history"),
              false,
              false),
          new Route("GET", Pattern.compile("/api/v1/context\\-resources/usage"), false, false),
          new Route("GET", Pattern.compile("/api/v2/capabilities"), false, false),
          new Route(
              "GET",
              Pattern.compile(
                  "/api/v2/capabilities/[A-Za-z0-9][A-Za-z0-9_.-]{0,99}\\?version=[A-Za-z0-9][A-Za-z0-9_.-]{0,31}"),
              false,
              false),
          new Route("POST", Pattern.compile("/api/v2/tasks"), true, true),
          new Route(
              "GET",
              Pattern.compile("/api/v2/tasks/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}"),
              false,
              false),
          new Route(
              "GET",
              Pattern.compile(
                  "/api/v2/tasks/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/execution"),
              false,
              false),
          new Route(
              "GET",
              Pattern.compile("/api/v2/tasks/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/usage"),
              false,
              false),
          new Route(
              "GET",
              Pattern.compile("/api/v2/tasks/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/result"),
              false,
              false),
          new Route(
              "POST",
              Pattern.compile("/api/v2/tasks/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/cancel"),
              true,
              true),
          new Route("POST", Pattern.compile("/api/v1/work\\-items"), true, true),
          new Route(
              "GET",
              Pattern.compile("/api/v1/work\\-items/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}"),
              false,
              false),
          new Route(
              "GET",
              Pattern.compile(
                  "/api/v1/work\\-items/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/inputs/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}"),
              false,
              false),
          new Route(
              "POST",
              Pattern.compile(
                  "/api/v1/work\\-items/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/inputs"),
              true,
              true),
          new Route(
              "POST",
              Pattern.compile(
                  "/api/v1/work\\-items/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/inputs/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/execute"),
              true,
              false),
          new Route(
              "POST",
              Pattern.compile(
                  "/api/v1/work\\-items/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/recovery"),
              true,
              true),
          new Route(
              "POST",
              Pattern.compile(
                  "/api/v1/work\\-items/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/inputs/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/retry"),
              true,
              true),
          new Route(
              "POST",
              Pattern.compile(
                  "/api/v1/work\\-items/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/transitions"),
              true,
              true),
          new Route(
              "POST",
              Pattern.compile(
                  "/api/v[12]/tasks/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/delivery\\-tools"),
              true,
              true),
          new Route(
              "POST",
              Pattern.compile(
                  "/api/v[12]/tasks/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/delivery\\-tools/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/start"),
              false,
              false),
          new Route(
              "POST",
              Pattern.compile(
                  "/api/v[12]/tasks/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/delivery\\-tools/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/receipt"),
              true,
              false),
          new Route(
              "GET",
              Pattern.compile(
                  "/api/v[12]/tasks/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/delivery\\-tools/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}"),
              false,
              false),
          new Route("POST", Pattern.compile("/api/v1/conversations"), true, true),
          new Route(
              "GET",
              Pattern.compile("/api/v1/conversations/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}"),
              false,
              false),
          new Route(
              "POST",
              Pattern.compile(
                  "/api/v1/conversations/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/turns"),
              true,
              true),
          new Route(
              "GET",
              Pattern.compile(
                  "/api/v1/conversations/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/turns/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}"),
              false,
              false),
          new Route(
              "POST",
              Pattern.compile(
                  "/api/v1/conversations/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/turns/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/cancel"),
              false,
              false),
          new Route(
              "POST",
              Pattern.compile(
                  "/api/v1/conversations/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/close"),
              false,
              false),
          new Route(
              "GET",
              Pattern.compile(
                  "/api/v1/conversations/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/inputs/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}"),
              false,
              false),
          new Route(
              "POST",
              Pattern.compile(
                  "/api/v1/conversations/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/inputs/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/submit"),
              false,
              true),
          new Route(
              "GET",
              Pattern.compile(
                  "/api/v1/conversations/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/deliveries"),
              false,
              false),
          new Route(
              "POST",
              Pattern.compile(
                  "/api/v1/conversations/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/deliveries/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}/ack"),
              false,
              false),
          new Route(
              "GET",
              Pattern.compile(
                  "/api/v1/work-items\\?(?:cursor=[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}&)?limit=(?:[1-9]|[1-9][0-9]|100)"),
              false,
              false));

  static void require(String method, String path, byte[] body, String key) {
    if (path == null
        || ROUTES.stream()
            .noneMatch(
                r ->
                    r.method().equals(method)
                        && r.path().matcher(path).matches()
                        && r.body() == (body != null)
                        && r.key() == (key != null))
        || key != null && !key.matches("[A-Za-z0-9_.:-]{1,128}"))
      throw new ProtocolException("INVALID_REQUEST");
  }

  static String uuid(String value) {
    if (value == null || !value.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}"))
      throw new ProtocolException("INVALID_REQUEST");
    return value;
  }

  static String identifier(String value, int max) {
    if (value == null || !value.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0," + (max - 1) + "}"))
      throw new ProtocolException("INVALID_REQUEST");
    return value;
  }
}
