package com.huawei.hisi.service;

import com.huawei.hisi.model.Project;
import com.huawei.hisi.model.ProjectMember;
import com.huawei.hisi.repository.ProjectRepository;
import com.huawei.hisi.repository.UserRepository;
import com.huawei.hisi.repository.UserRepository.UserWithPassword;
import com.huawei.hisi.service.ProjectAccessService.Caller;
import com.huawei.hisi.service.ProjectAccessService.Decision;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** v6.0 2.1：项目读可及裁决（design §5：ADMIN 全部；负责人/成员读本项目；其余拒绝）。 */
@ExtendWith(MockitoExtension.class)
class ProjectAccessServiceTest {

    private static final String PROJECT_ID = "p1";
    private static final Project PROJECT = new Project(PROJECT_ID, "demo", null, "D:/proj/demo", "master", "root", 1L, 2L, "PRIVATE");
    private static final Project TEAM_PROJECT = new Project("p2", "open", null, null, "master", "root", 1L, 2L, "TEAM");
    private static final Caller ADMIN = new Caller("root", true);

    @Mock
    private ProjectRepository projectRepository;
    @Mock
    private UserRepository userRepository;

    private ProjectAccessService service;

    @BeforeEach
    void setUp() {
        service = new ProjectAccessService(projectRepository, userRepository);
    }

    private void projectExists() {
        when(projectRepository.findById(PROJECT_ID)).thenReturn(Optional.of(PROJECT));
    }

    private void user(long id, String username) {
        when(userRepository.findByUsername(username)).thenReturn(Optional.of(new UserWithPassword(id, username, "x", "MEMBER", "ACTIVE", 1L)));
    }

    @Test
    void adminCanReadEveryProject() {
        projectExists();

        ProjectAccessService.Grant grant = service.authorizeRead(ADMIN, PROJECT_ID);

        assertEquals(Decision.OK, grant.decision());
        assertSame(PROJECT, grant.project());
        verify(userRepository, never()).findByUsername(anyString());
    }

    @Test
    void memberAndLeadCanReadTheirProject() {
        projectExists();
        user(7L, "alice");
        user(8L, "lead");
        when(projectRepository.findMember(PROJECT_ID, 7L)).thenReturn(Optional.of(
                new ProjectMember(1L, PROJECT_ID, 7L, "alice", "MEMBER", "APPROVED", 1L)));
        when(projectRepository.findMember(PROJECT_ID, 8L)).thenReturn(Optional.of(
                new ProjectMember(2L, PROJECT_ID, 8L, "lead", "LEAD", "APPROVED", 1L)));

        assertEquals(Decision.OK, service.authorizeRead(new Caller("alice", false), PROJECT_ID).decision());
        assertEquals(Decision.OK, service.authorizeRead(new Caller("lead", false), PROJECT_ID).decision());
    }

    @Test
    void nonMemberIsForbidden() {
        projectExists();
        user(9L, "bob");
        when(projectRepository.findMember(PROJECT_ID, 9L)).thenReturn(Optional.empty());

        ProjectAccessService.Grant grant = service.authorizeRead(new Caller("bob", false), PROJECT_ID);

        assertEquals(Decision.FORBIDDEN, grant.decision());
        assertNull(grant.project(), "拒绝时不带项目条目");
    }

    @Test
    void unknownOrMissingCallerIsForbidden() {
        projectExists();
        when(userRepository.findByUsername("ghost")).thenReturn(Optional.empty());

        assertEquals(Decision.FORBIDDEN, service.authorizeRead(new Caller("ghost", false), PROJECT_ID).decision());
        assertEquals(Decision.FORBIDDEN, service.authorizeRead(null, PROJECT_ID).decision());
        assertEquals(Decision.FORBIDDEN, service.authorizeRead(new Caller(null, false), PROJECT_ID).decision());
    }

    @Test
    void unknownProjectIsNotFoundWithoutLookingUpTheUser() {
        when(projectRepository.findById("nope")).thenReturn(Optional.empty());

        assertEquals(Decision.PROJECT_NOT_FOUND, service.authorizeRead(ADMIN, "nope").decision());
        assertEquals(Decision.PROJECT_NOT_FOUND, service.authorizeRead(ADMIN, "  ").decision());
        assertEquals(Decision.PROJECT_NOT_FOUND, service.authorizeRead(ADMIN, null).decision());
        verify(userRepository, never()).findByUsername(anyString());
        verify(projectRepository, never()).findMember(anyString(), anyLong());
    }

    @Test
    void teamVisibilityAllowsAnyLoggedInUser() {
        when(projectRepository.findById("p2")).thenReturn(Optional.of(TEAM_PROJECT));
        user(9L, "bob");
        when(projectRepository.findMember("p2", 9L)).thenReturn(Optional.empty());

        ProjectAccessService.Grant grant = service.authorizeRead(new Caller("bob", false), "p2");

        assertEquals(Decision.OK, grant.decision());
        assertSame(TEAM_PROJECT, grant.project());
    }

    @Test
    void pendingApplicationDoesNotCountAsMember() {
        projectExists();
        user(10L, "carol");
        when(projectRepository.findMember(PROJECT_ID, 10L)).thenReturn(Optional.of(
                new ProjectMember(3L, PROJECT_ID, 10L, "carol", "MEMBER", "PENDING", 1L)));

        assertEquals(Decision.FORBIDDEN, service.authorizeRead(new Caller("carol", false), PROJECT_ID).decision());
    }
}
