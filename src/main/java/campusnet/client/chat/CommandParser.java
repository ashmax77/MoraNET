package campusnet.client.chat;

import java.util.ArrayList;
import java.util.List;

/**
 * Parses console input into client commands (M2).
 *
 * Supported commands:
 * - Plain text: sends MSG {@code <text>}
 * - /login {@code <user>} {@code <pass>}: sends AUTH {@code <user>} {@code <pass>}
 * - /pm {@code <user>} {@code <text>}: sends PRIVATE {@code <user>} {@code <text>}
 * - /list: sends LIST
 * - /put {@code <path>}: initiates file upload
 * - /get {@code <name>} [dest]: initiates file download (quote names/paths that contain spaces)
 * - /info: displays local network interface information
 * - /discover: discovers servers on the local network
 * - /ping: sends PING
 * - /quit: sends QUIT and exits
 * - /help: shows help menu
 */
public class CommandParser {

    /**
     * Types of commands produced by the parser.
     */
    public enum CommandType {
        MSG,
        AUTH,
        PRIVATE,
        LIST,
        PING,
        QUIT,
        PUT,
        GET,
        INFO,
        DISCOVER,
        HELP,
        EMPTY,
        INVALID
    }

    /**
     * Represents a parsed command outcome.
     *
     * @param type the type of command
     * @param wirePayload the formatted wire protocol payload to be sent (if applicable)
     * @param primaryArg the primary argument (e.g. file path for PUT, target user for PRIVATE, file name for GET)
     * @param secondaryArg the secondary argument (e.g. destination path for GET)
     * @param errorMessage the error message if the command syntax was invalid
     */
    public record ParsedCommand(
            CommandType type,
            String wirePayload,
            String primaryArg,
            String secondaryArg,
            String errorMessage
    ) {
        /**
         * Returns true if this command generates a standard chat server wire frame.
         */
        public boolean isWireFrame() {
            return type == CommandType.MSG
                    || type == CommandType.AUTH
                    || type == CommandType.PRIVATE
                    || type == CommandType.LIST
                    || type == CommandType.PING
                    || type == CommandType.QUIT;
        }

        /**
         * Returns true if the command was empty.
         */
        public boolean isEmpty() {
            return type == CommandType.EMPTY;
        }

        /**
         * Returns true if the command was invalid.
         */
        public boolean isInvalid() {
            return type == CommandType.INVALID;
        }
    }

    public static final String HELP_TEXT = """
            Available commands:
              <text>                  Send a broadcast chat message
              /login <user> <pass>    Log in with username and password
              /pm <user> <text>       Send a private message to a specific user
              /list                   List online users
              /put <path>             Upload a local file to the server
              /get <name> [dest]      Download a file (quote names with spaces)
              /info                   Show local network interface diagnostics
              /discover               Search for CampusNet servers on the LAN
              /ping                   Send a ping to the server
              /quit                   Disconnect and exit
              /help                   Show this help message""";

    /**
     * Parses a single line of console input into a {@link ParsedCommand}.
     *
     * @param rawLine the raw console line entered by the user
     * @return a structured {@link ParsedCommand}
     */
    public ParsedCommand parse(String rawLine) {
        if (rawLine == null) {
            return new ParsedCommand(CommandType.EMPTY, null, null, null, null);
        }

        String line = rawLine.trim();
        if (line.isEmpty()) {
            return new ParsedCommand(CommandType.EMPTY, null, null, null, null);
        }

        // Plain text message (not starting with '/')
        if (!line.startsWith("/")) {
            return new ParsedCommand(CommandType.MSG, "MSG " + rawLine, null, null, null);
        }

        // Split into command and arguments
        int firstSpace = line.indexOf(' ');
        String command = (firstSpace == -1 ? line.substring(1) : line.substring(1, firstSpace)).toLowerCase();
        String args = (firstSpace == -1 ? "" : line.substring(firstSpace + 1)).trim();

        return switch (command) {
            case "login" -> parseLogin(args);
            case "pm" -> parsePrivateMessage(args);
            case "list" -> new ParsedCommand(CommandType.LIST, "LIST", null, null, null);
            case "ping" -> new ParsedCommand(CommandType.PING, "PING", null, null, null);
            case "quit", "exit" -> new ParsedCommand(CommandType.QUIT, "QUIT", null, null, null);
            case "put" -> parsePut(args);
            case "get" -> parseGet(args);
            case "info" -> new ParsedCommand(CommandType.INFO, null, null, null, null);
            case "discover" -> new ParsedCommand(CommandType.DISCOVER, null, null, null, null);
            case "help", "?" -> new ParsedCommand(CommandType.HELP, null, null, null, null);
            default -> new ParsedCommand(
                    CommandType.INVALID,
                    null,
                    null,
                    null,
                    "Unknown command: /" + command + ". Type /help for available commands."
            );
        };
    }

    private ParsedCommand parseLogin(String args) {
        if (args.isEmpty()) {
            return new ParsedCommand(CommandType.INVALID, null, null, null, "Usage: /login <user> <pass>");
        }
        String[] parts = args.split("\\s+", 2);
        if (parts.length < 2 || parts[0].isEmpty() || parts[1].isEmpty()) {
            return new ParsedCommand(CommandType.INVALID, null, null, null, "Usage: /login <user> <pass>");
        }
        return new ParsedCommand(CommandType.AUTH, "AUTH " + parts[0] + " " + parts[1], parts[0], parts[1], null);
    }

    private ParsedCommand parsePrivateMessage(String args) {
        if (args.isEmpty()) {
            return new ParsedCommand(CommandType.INVALID, null, null, null, "Usage: /pm <user> <text>");
        }
        int spaceIdx = args.indexOf(' ');
        if (spaceIdx == -1) {
            return new ParsedCommand(CommandType.INVALID, null, null, null, "Usage: /pm <user> <text>");
        }
        String targetUser = args.substring(0, spaceIdx).trim();
        String messageText = args.substring(spaceIdx + 1).trim();
        if (targetUser.isEmpty() || messageText.isEmpty()) {
            return new ParsedCommand(CommandType.INVALID, null, null, null, "Usage: /pm <user> <text>");
        }
        return new ParsedCommand(CommandType.PRIVATE, "PRIVATE " + targetUser + " " + messageText, targetUser, messageText, null);
    }

    private ParsedCommand parsePut(String args) {
        if (args.isEmpty()) {
            return new ParsedCommand(CommandType.INVALID, null, null, null, "Usage: /put <path>");
        }
        // Strip surrounding quotes if user provided a quoted path
        String path = unquote(args);
        return new ParsedCommand(CommandType.PUT, null, path, null, null);
    }

    private ParsedCommand parseGet(String args) {
        if (args.isEmpty()) {
            return new ParsedCommand(CommandType.INVALID, null, null, null, "Usage: /get <name> [dest]");
        }

        final List<String> tokens;
        try {
            tokens = tokenizeArgs(args);
        } catch (IllegalArgumentException e) {
            return new ParsedCommand(CommandType.INVALID, null, null, null, e.getMessage());
        }
        if (tokens.isEmpty() || tokens.get(0).isEmpty()) {
            return new ParsedCommand(CommandType.INVALID, null, null, null, "Usage: /get <name> [dest]");
        }

        if (tokens.size() == 1) {
            return new ParsedCommand(CommandType.GET, null, tokens.get(0), null, null);
        }

        // Path-like final token is the destination; everything before it is the remote name
        // (supports "/get Final Report.pdf downloads/saved.pdf").
        if (looksLikeLocalPath(tokens.get(tokens.size() - 1))) {
            String fileName = String.join(" ", tokens.subList(0, tokens.size() - 1));
            String destination = tokens.get(tokens.size() - 1);
            return new ParsedCommand(CommandType.GET, null, fileName, destination, null);
        }

        // Unquoted multi-word input with no path-like destination is a spaced remote name
        // (e.g. /get Final Report.pdf).
        if (!containsQuote(args)) {
            return new ParsedCommand(CommandType.GET, null, String.join(" ", tokens), null, null);
        }

        // Quoted name with a non-path destination: first token is name, remainder is dest.
        String fileName = tokens.get(0);
        String destination = String.join(" ", tokens.subList(1, tokens.size()));
        return new ParsedCommand(CommandType.GET, null, fileName, destination, null);
    }

    /**
     * Splits arguments into tokens while preserving quoted substrings that contain spaces.
     *
     * @throws IllegalArgumentException if a quote is opened but never closed
     */
    private static List<String> tokenizeArgs(String args) {
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        Character quote = null;

        for (int i = 0; i < args.length(); i++) {
            char c = args.charAt(i);
            if (quote != null) {
                if (c == quote) {
                    quote = null;
                } else {
                    current.append(c);
                }
                continue;
            }
            if (c == '"' || c == '\'') {
                quote = c;
                continue;
            }
            if (Character.isWhitespace(c)) {
                if (current.length() > 0) {
                    tokens.add(current.toString());
                    current.setLength(0);
                }
                continue;
            }
            current.append(c);
        }

        if (quote != null) {
            throw new IllegalArgumentException(
                    "Unclosed quote in /get arguments. Usage: /get <name> [dest]");
        }

        if (current.length() > 0) {
            tokens.add(current.toString());
        }
        return tokens;
    }

    private static boolean containsQuote(String s) {
        return s.indexOf('"') >= 0 || s.indexOf('\'') >= 0;
    }

    private static boolean looksLikeLocalPath(String token) {
        return token.contains("/")
                || token.contains("\\")
                || token.equals(".")
                || token.equals("..")
                || token.startsWith("./")
                || token.startsWith(".\\")
                || token.startsWith("../")
                || token.startsWith("..\\");
    }

    private String unquote(String s) {
        if (s == null) {
            return null;
        }
        String trimmed = s.trim();
        if ((trimmed.startsWith("\"") && trimmed.endsWith("\"")) || (trimmed.startsWith("'") && trimmed.endsWith("'"))) {
            if (trimmed.length() >= 2) {
                return trimmed.substring(1, trimmed.length() - 1);
            }
        }
        return trimmed;
    }
}
