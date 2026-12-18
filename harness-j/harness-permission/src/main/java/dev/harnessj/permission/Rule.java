package dev.harnessj.permission;

/**
 * 权限三态与规则。[JC F-17][OC permission/index.ts][详细设计 §6.1]
 */
public record Rule(String tool, String pattern, Action action) {

    public enum Action {ALLOW, ASK, DENY}

    public record Decision(Action action, String reason) {
        public static Decision allow() {
            return new Decision(Action.ALLOW, "");
        }

        public static Decision deny(String reason) {
            return new Decision(Action.DENY, reason);
        }

        public static Decision ask(String reason) {
            return new Decision(Action.ASK, reason);
        }

        public boolean allowed() {
            return action == Action.ALLOW;
        }

        public boolean blocked() {
            return action == Action.DENY;
        }
    }
}
