package com.haodaone.home;

import com.haodaone.common.exception.BadRequestException;
import com.haodaone.company.repository.CompanyRepository;
import com.haodaone.security.AuthorizationService;
import com.haodaone.user.entity.User;
import com.haodaone.user.repository.UserRepository;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Set;

/**
 * First-run guidance state: whether the workspace admin has answered the welcome popup (stored on the company,
 * so a second admin is not asked again) and whether this person has seen the product tour (stored per user).
 */
@Service
public class WorkspaceOnboardingService {

    static final Set<String> CHOICES = Set.of("SETUP", "TOUR", "SKIP");

    /** showWelcome: an admin whose company has not answered the popup yet. */
    public record OnboardingState(boolean admin, String choice, boolean showWelcome, boolean tourCompleted,
                                  String industry, String companySize) { }

    private final UserRepository users;
    private final CompanyRepository companies;
    private final AuthorizationService authorization;
    private final Clock clock;

    public WorkspaceOnboardingService(UserRepository users, CompanyRepository companies, AuthorizationService authorization, Clock clock) {
        this.users = users;
        this.companies = companies;
        this.authorization = authorization;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public OnboardingState state() {
        User me = me();
        boolean admin = isAdmin();
        String choice = me.getCompany() == null ? null : me.getCompany().getOnboardingChoice();
        boolean demo = me.getCompany() != null && me.getCompany().isDemo();
        var company = me.getCompany();
        return new OnboardingState(admin, choice, admin && !demo && company != null && choice == null, me.getTourCompletedAt() != null,
                company == null ? null : company.getIndustry(), company == null ? null : company.getCompanySize());
    }

    @Transactional
    public OnboardingState choose(String choice) {
        String value = choice == null ? "" : choice.trim().toUpperCase();
        if (!CHOICES.contains(value)) throw new BadRequestException("Choice must be SETUP, TOUR or SKIP");
        if (!isAdmin()) throw new org.springframework.security.access.AccessDeniedException("Only workspace admins answer the welcome popup");
        User me = me();
        if (me.getCompany() == null) throw new BadRequestException("Company context is required");
        var company = companies.findById(me.getCompany().getId()).orElseThrow(() -> new BadRequestException("COMPANY_NOT_FOUND"));
        company.setOnboardingChoice(value);
        companies.save(company);
        return state();
    }

    @Transactional
    public OnboardingState setTourCompleted(boolean completed) {
        User me = me();
        me.setTourCompletedAt(completed ? LocalDateTime.now(clock) : null);
        users.save(me);
        return state();
    }

    private boolean isAdmin() {
        return authorization.hasOrganizationScope("EMPLOYEE_MANAGE");
    }

    private User me() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null) throw new BadRequestException("Not signed in");
        return users.findByUsernameAndDeletedFalse(auth.getName())
                .orElseThrow(() -> new BadRequestException("User not found"));
    }
}
