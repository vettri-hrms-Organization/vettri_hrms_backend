package com.haodaone.home;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** Home page data for the signed-in person. Each module applies its own permission checks. */
@RestController
@RequestMapping("/api/home")
@PreAuthorize("isAuthenticated()")
public class HomeController {

    private final HomeService service;
    private final WorkspaceOnboardingService onboarding;

    public HomeController(HomeService service, WorkspaceOnboardingService onboarding) {
        this.service = service;
        this.onboarding = onboarding;
    }

    public record ChoiceRequest(String choice) { }
    public record TourRequest(Boolean completed) { }

    /** First-run state: show the welcome popup? has this person seen the product tour? */
    @GetMapping("/onboarding")
    public WorkspaceOnboardingService.OnboardingState onboarding() { return onboarding.state(); }

    /** The admin's welcome-popup answer (SETUP, TOUR or SKIP), kept on the company so it is asked once. */
    @PutMapping("/onboarding/choice")
    public WorkspaceOnboardingService.OnboardingState choose(@RequestBody ChoiceRequest request) {
        return onboarding.choose(request == null ? null : request.choice());
    }

    /** Marks the product tour finished (or, with completed=false, resets it so "Take the tour" can replay it). */
    @PutMapping("/onboarding/tour")
    public WorkspaceOnboardingService.OnboardingState tour(@RequestBody(required = false) TourRequest request) {
        return onboarding.setTourCompleted(request == null || request.completed() == null || request.completed());
    }

    @GetMapping("/todos")
    public List<HomeService.Todo> todos() { return service.todos(); }

    @GetMapping("/today")
    public HomeService.Today today() { return service.today(); }

    @GetMapping("/setup")
    public HomeService.Setup setup() { return service.setup(); }
}
