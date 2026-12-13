package ai.csap.apidoc.team.perm;

import java.util.List;

import ai.csap.apidoc.team.auth.Role;

/** 一个接口的敏感标记与规则锁定(契约 team-1.6 第 2.2 节)。minRole 为 null = 不敏感。 */
public record ApiAcl(String service, String apiKey, Role minRole, boolean rulesLocked, List<String> methods, List<String> paths,
                     String updatedBy, long updatedAt) {
}
