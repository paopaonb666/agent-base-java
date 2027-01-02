package io.github.paopaonb666.agentbase.entrypoints.server;

import io.github.paopaonb666.agentbase.core.governance.GovernanceRuntime;
import io.github.paopaonb666.agentbase.core.security.Identity;
import io.github.paopaonb666.agentbase.core.security.RequiresPermission;
import io.github.paopaonb666.agentbase.core.security.TenantContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

/** 基于 @RequiresPermission 的声明式权限拦截器。 */
public final class PermissionInterceptor implements HandlerInterceptor {

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (!(handler instanceof HandlerMethod method)) {
            return true;
        }
        RequiresPermission required = AnnotatedElementUtils.findMergedAnnotation(method.getMethod(), RequiresPermission.class);
        if (required == null) {
            required = AnnotatedElementUtils.findMergedAnnotation(method.getBeanType(), RequiresPermission.class);
        }
        if (required == null) {
            return true;
        }
        Identity identity = TenantContext.current();
        if (identity == null) {
            Object attr = request.getAttribute(IdentityFilter.IDENTITY_ATTR);
            if (attr instanceof Identity id) {
                identity = id;
            }
        }
        try {
            GovernanceRuntime.current().authorization().require(identity, required.value());
        } catch (SecurityException e) {
            throw new HttpError(403, ErrorCode.FORBIDDEN, e.getMessage());
        }
        return true;
    }
}
