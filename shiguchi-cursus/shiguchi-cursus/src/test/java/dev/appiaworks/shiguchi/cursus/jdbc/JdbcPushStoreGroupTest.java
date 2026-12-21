package dev.appiaworks.shiguchi.cursus.jdbc;

import static org.assertj.core.api.Assertions.assertThat;

import dev.appiaworks.shiguchi.cursus.PushEvent;
import dev.appiaworks.shiguchi.cursus.PushProperties;
import dev.appiaworks.shiguchi.cursus.PushStore.Claimed;
import dev.appiaworks.shiguchi.cursus.PushStore.GroupStatus;
import dev.appiaworks.shiguchi.cursus.Topic;
import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.jdbc.core.JdbcTemplate;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class JdbcPushStoreGroupTest {

    private static final String GROUP = "workers";
    /** Long enough that a slow CI round trip never counts as an expired claim. */
    private static final Duration DEADLINE = Duration.ofSeconds(3);
    /** The redelivery scenario's own deadline. */
    private static final Duration SHORT_DEADLINE = Duration.ofMillis(300);

    private static final Duration EXPIRY = Duration.ofHours(1);
    private static final Duration HOUR = Duration.ofHours(1);

    private String table;
    private String sessionTable;
    private String groupTable;
    private JdbcTemplate jdbc;
    private JdbcPushStore store;

    private final Topic jobs = Topic.parse("jobs:q");

    abstract JdbcTestDatabase database();

    @BeforeAll
    void start() {
        JdbcTestDatabase database = database();
        table = database.table("push_event_group_test");
        sessionTable = JdbcPushSchema.sessionTable(table);
        groupTable = JdbcPushSchema.groupTable(table);
        jdbc = new JdbcTemplate(database.dataSource(getClass().getSimpleName()));
        PushProperties.Jdbc config = new PushProperties.Jdbc();
        config.setTable(table);
        config.setTrimEvery(1);
        config.setSweepInterval(Duration.ZERO);
        store = new JdbcPushStore(jdbc.getDataSource(), config);
        store.afterPropertiesSet();
    }

    private JdbcPushStore newStore() {
        PushProperties.Jdbc config = new PushProperties.Jdbc();
        config.setTable(table);
        config.setSweepInterval(Duration.ZERO);
        return new JdbcPushStore(jdbc.getDataSource(), config);
    }

    @AfterAll
    void stop() {
        if (store != null) store.destroy();
    }

    @BeforeEach
    void clear() {
        jdbc.update("DELETE FROM " + table);
        jdbc.update("DELETE FROM " + sessionTable);
        jdbc.update("DELETE FROM " + groupTable);
    }

    private PushEvent append() {
        PushEvent event = new PushEvent(jobs, null, "{}".getBytes(), null, null, null);
        return store.append(event, 10, HOUR).block();
    }

    private List<Claimed> claimWithin(String member, Duration deadline) {
        return store.claim(GROUP, jobs, member, 1, deadline, EXPIRY)
                .collectList()
                .block(Duration.ofSeconds(10));
    }

    private List<Claimed> claim(String member, int max) {
        return store.claim(GROUP, jobs, member, max, DEADLINE, EXPIRY)
                .collectList()
                .block();
    }

    /** Creates the group: one event appended so the topic exists, then one empty claim. */
    private void openGroup() {
        append();
        assertThat(claim("m1", 10)).isEmpty();
    }

    private static List<String> ids(List<Claimed> claimed) {
        return claimed.stream().map(c -> c.event().id()).toList();
    }

    private static void assertHandedOut(List<Claimed> claimed, PushEvent event, int deliveries) {
        assertThat(claimed).hasSize(1);
        assertThat(claimed.get(0).event().id()).isEqualTo(event.id());
        assertThat(claimed.get(0).deliveries()).isEqualTo(deliveries);
    }

    @Test
    @DisplayName(
            "GIVEN the Postgres store WHEN consumer groups and claim-table naming are checked SHOULD keep claims in push_event_group")
    void given_postgresStore_when_consumerGroupsAndNamingChecked_should_keepClaimsInGroupTable() {
        assertThat(store.consumerGroups()).isTrue();
        assertThat(JdbcPushSchema.groupTable("push_event")).isEqualTo("push_event_group");
        assertThat(JdbcPushSchema.statements(store.dialect(), "push_event"))
                .anyMatch(sql -> sql.startsWith("CREATE TABLE") && sql.contains(" push_event_group ("));
    }

    @Test
    @DisplayName(
            "GIVEN a topic with two events and a new group WHEN the group claims before and after a third append SHOULD hand out only the third event, once")
    void given_newGroupAtHead_when_claimedBeforeAndAfterAppend_should_handOutOnlyNewEvent() {
        append();
        append();
        assertThat(claim("m1", 10)).isEmpty();

        PushEvent e3 = append();

        assertHandedOut(claim("m1", 10), e3, 1);
    }

    @Test
    @DisplayName(
            "GIVEN a group with four new events WHEN two members claim them in turns and then claim again SHOULD hand each event to exactly one member")
    void given_fourEvents_when_twoMembersClaim_should_handEachEventToExactlyOneMember() {
        openGroup();
        PushEvent e1 = append();
        PushEvent e2 = append();
        PushEvent e3 = append();
        PushEvent e4 = append();

        List<Claimed> first = claim("m1", 2);
        List<Claimed> second = claim("m2", 10);

        assertThat(first).hasSize(2);
        assertThat(second).hasSize(2);
        assertThat(claim("m1", 10)).isEmpty();
        assertThat(claim("m2", 10)).isEmpty();
        List<String> handed =
                Stream.concat(ids(first).stream(), ids(second).stream()).toList();
        assertThat(handed).doesNotHaveDuplicates().containsExactlyInAnyOrder(e1.id(), e2.id(), e3.id(), e4.id());
    }

    @Test
    @DisplayName(
            "GIVEN m1 holds an event WHEN another member acks it and then the holder acks it twice SHOULD accept only the holder's first ack")
    void given_claimedEvent_when_ackedByOtherThenHolder_should_acceptOnlyHoldersFirstAck() {
        openGroup();
        PushEvent e1 = append();
        assertHandedOut(claim("m1", 1), e1, 1);

        assertThat(store.ackGroup(GROUP, jobs, "m2", e1.id()).block()).isFalse();
        assertThat(store.ackGroup(GROUP, jobs, "m1", e1.id()).block()).isTrue();
        assertThat(store.ackGroup(GROUP, jobs, "m1", e1.id()).block()).isFalse();
    }

    @Test
    @DisplayName(
            "GIVEN m1 claimed an event and never acked it WHEN the deadline passes and m2 then m1 claim SHOULD redeliver it with a rising delivery count")
    void given_unackedClaim_when_deadlinePassesAndMembersClaim_should_redeliverWithRisingCount()
            throws InterruptedException {
        openGroup();
        PushEvent e1 = append();
        assertHandedOut(claimWithin("m1", SHORT_DEADLINE), e1, 1);

        Thread.sleep(600);
        assertHandedOut(claimWithin("m2", SHORT_DEADLINE), e1, 2);

        Thread.sleep(600);
        assertHandedOut(claimWithin("m1", SHORT_DEADLINE), e1, 3);
    }

    @Test
    @DisplayName(
            "GIVEN m1 holds an event WHEN m1 releases its claims and m2 claims right away SHOULD hand m2 the event as a redelivery")
    void given_heldClaim_when_releasedAndAnotherMemberClaims_should_redeliverImmediately() {
        openGroup();
        PushEvent e1 = append();
        assertHandedOut(claim("m1", 1), e1, 1);

        assertThat(store.releaseClaims(GROUP, jobs, "m1").block()).isEqualTo(1L);

        assertHandedOut(claim("m2", 1), e1, 2);
    }

    @Test
    @DisplayName(
            "GIVEN m1 holds two events and m2 holds one WHEN the groups are listed SHOULD show one row with three pending and two members, filtered by prefix")
    void given_twoMembersHoldClaims_when_groupsListed_should_showPendingMembersAndCursor() {
        openGroup();
        append();
        append();
        append();
        assertThat(claim("m1", 2)).hasSize(2);
        assertThat(claim("m2", 1)).hasSize(1);

        List<GroupStatus> all = store.groups(null, 10).collectList().block();
        assertThat(all).hasSize(1);
        GroupStatus row = all.get(0);
        assertThat(row.group()).isEqualTo(GROUP);
        assertThat(row.topic()).isEqualTo(jobs);
        assertThat(row.pending()).isEqualTo(3L);
        assertThat(row.members()).isEqualTo(2L);
        assertThat(row.cursor()).isNotNull();

        assertThat(store.groups("wor", 10).collectList().block()).hasSize(1);
        assertThat(store.groups("zzz", 10).collectList().block()).isEmpty();
    }

    @Test
    @DisplayName(
            "GIVEN a group that handed out an event WHEN the group is dropped SHOULD remove it, and a later claim SHOULD start a fresh group at the head")
    void given_groupThatHandedOutEvent_when_dropped_should_startFreshAtHead() {
        openGroup();
        PushEvent e1 = append();
        assertHandedOut(claim("m1", 10), e1, 1);

        assertThat(store.dropGroup(GROUP).block()).isGreaterThanOrEqualTo(1L);
        assertThat(store.groups(null, 10).collectList().block()).isEmpty();

        // The fresh group starts at the head, so e1 (appended before the drop) is not handed out again.
        assertThat(claim("m1", 10)).isEmpty();
        PushEvent e2 = append();
        assertHandedOut(claim("m1", 10), e2, 1);
    }

    @Test
    @DisplayName(
            "GIVEN a group with 250 new events WHEN one member claims them all in one call SHOULD hand out every event once, in order, with one claim row each")
    void given_manyEvents_when_oneMemberClaimsAll_should_handOutEachOnceInOrder() {
        openGroup();
        List<String> expected = new java.util.ArrayList<>();
        for (int i = 0; i < 250; i++) {
            PushEvent event = new PushEvent(jobs, null, "{}".getBytes(), null, null, null);
            expected.add(store.append(event, 1000, HOUR).block().id());
        }

        List<Claimed> claimed = claim("m1", 1000);

        assertThat(ids(claimed)).containsExactlyElementsOf(expected);
        assertThat(claimed).allMatch(c -> c.deliveries() == 1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + groupTable, Long.class))
                .isEqualTo(250L);
        assertThat(claim("m2", 1000)).isEmpty();
    }

    @Test
    @DisplayName(
            "GIVEN a group whose claims lapsed WHEN another member reclaims with a smaller max SHOULD take the oldest events and count one more delivery for each")
    void given_lapsedClaims_when_reclaimedWithSmallerMax_should_takeOldestAndCountDelivery() throws Exception {
        openGroup();
        List<String> expected = new java.util.ArrayList<>();
        for (int i = 0; i < 10; i++) expected.add(append().id());
        assertThat(claim("m1", 10)).hasSize(10);
        jdbc.update("UPDATE " + groupTable + " SET claimed_at = 1");

        List<Claimed> taken = claim("m2", 4);

        assertThat(ids(taken)).containsExactlyElementsOf(expected.subList(0, 4));
        assertThat(taken).allMatch(c -> c.deliveries() == 2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + groupTable + " WHERE claimed_by = 'm2'", Long.class))
                .isEqualTo(4L);
    }

    @Test
    @DisplayName(
            "GIVEN an event another member already staged WHEN a member claims that range SHOULD skip it and keep the cursor consistent")
    void given_eventAlreadyClaimedByRival_when_memberClaims_should_skipIt() {
        openGroup();
        PushEvent e1 = append();
        PushEvent e2 = append();
        PushEvent e3 = append();
        jdbc.update(
                "INSERT INTO " + groupTable
                        + " (group_name, topic, event_id, claimed_by, claimed_at, deliveries, msg_key)"
                        + " VALUES (?, ?, ?, 'rival', ?, 1, NULL)",
                GROUP,
                jobs.toString(),
                Long.parseLong(e2.id()),
                System.currentTimeMillis());

        List<Claimed> claimed = claim("m1", 10);

        assertThat(ids(claimed)).containsExactly(e1.id(), e3.id());
        assertThat(claim("m1", 10)).isEmpty();
    }

    @Test
    @DisplayName(
            "GIVEN an install created before the claim indexes existed WHEN the schema runs again SHOULD add them and leave the data alone")
    void given_installWithoutClaimIndexes_when_schemaRunsAgain_should_addThem() {
        openGroup();
        PushEvent e1 = append();
        assertThat(claim("m1", 10)).hasSize(1);
        String index = table.replace('.', '_') + "_group_claimed";
        jdbc.execute("DROP INDEX " + index);

        newStore().afterPropertiesSet();

        // Present again: a second drop only succeeds if the run recreated it. Rows are untouched.
        jdbc.execute("DROP INDEX " + index);
        newStore().afterPropertiesSet();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + groupTable, Long.class))
                .isEqualTo(1L);
        assertThat(e1.id()).isNotNull();
    }
}
