// File managed by WebFX (DO NOT EDIT MANUALLY)

module modality.crm.server.person.plugin {

    // Direct dependencies modules
    requires modality.base.shared.entities;
    requires modality.crm.server.authn.gateway.shared;
    requires modality.crm.shared.authn;
    requires webfx.platform.ast;
    requires webfx.platform.async;
    requires webfx.platform.boot;
    requires webfx.platform.conf;
    requires webfx.platform.console;
    requires webfx.platform.substitution;
    requires webfx.platform.util;
    requires webfx.stack.com.bus;
    requires webfx.stack.com.bus.call;
    requires webfx.stack.db.query;
    requires webfx.stack.db.submit;
    requires webfx.stack.orm.datasourcemodel.service;
    requires webfx.stack.orm.entity;
    requires webfx.stack.session.state;

    // Exported packages
    exports one.modality.crm.server.person;

    // Provided services
    provides dev.webfx.platform.boot.spi.ApplicationJob with one.modality.crm.server.person.MemberMailJob;
    provides dev.webfx.stack.com.bus.call.spi.BusCallEndpoint with one.modality.crm.server.person.MergeDuplicatePersonsEndpoint, one.modality.crm.server.person.RevokeLinkEndpoint, one.modality.crm.server.person.CreateInvitationEndpoint, one.modality.crm.server.person.ApproveInvitationEndpoint, one.modality.crm.server.person.DeclineInvitationEndpoint, one.modality.crm.server.person.CancelInvitationEndpoint, one.modality.crm.server.person.SeeInvitationAnswerEndpoint, one.modality.crm.server.person.AcceptDeclinedInvitationEndpoint, one.modality.crm.server.person.UpdatePersonDetailsEndpoint, one.modality.crm.server.person.AddMemberEndpoint, one.modality.crm.server.person.CreateAccountOwnerEndpoint, one.modality.crm.server.person.UpdateCustomerEndpoint, one.modality.crm.server.person.UpdateUserEndpoint, one.modality.crm.server.person.CreateBackofficeLoginEndpoint, one.modality.crm.server.person.SetResidentEndpoint, one.modality.crm.server.person.UpdateResidentEndpoint, one.modality.crm.server.person.MergeIntoAccountEndpoint, one.modality.crm.server.person.RemoveCustomersEndpoint, one.modality.crm.server.person.ClaimMembersEndpoint, one.modality.crm.server.person.RequestRefundEndpoint, one.modality.crm.server.person.ContactCentreEndpoint, one.modality.crm.server.person.SendDocumentLetterEndpoint, one.modality.crm.server.person.ReadDocumentMailEndpoint, one.modality.crm.server.person.ArrivalsByDayEndpoint, one.modality.crm.server.person.PreviewDocumentLetterEndpoint, one.modality.crm.server.person.EmailHasAccountEndpoint, one.modality.crm.server.person.ChatTypingSignalEndpoint, one.modality.crm.server.person.MatchingAccountsEndpoint, one.modality.crm.server.person.AnswerVolunteerArrivalEndpoint, one.modality.crm.server.person.AnswerVolunteerDatesEndpoint, one.modality.crm.server.person.GetUserSettingsEndpoint, one.modality.crm.server.person.PatchUserSettingsEndpoint, one.modality.crm.server.person.ClaimableMembersEndpoint, one.modality.crm.server.person.ManagerAccountOwnersEndpoint, one.modality.crm.server.person.MembersWithOwnAccountEndpoint, one.modality.crm.server.person.AuthorizedMemberLinksEndpoint, one.modality.crm.server.person.LinkedMemberGendersEndpoint, one.modality.crm.server.person.LivestreamSupportCountsEndpoint, one.modality.crm.server.person.ClaimableBookingsEndpoint, one.modality.crm.server.person.PushSubscriptionIdEndpoint, one.modality.crm.server.person.SubscribePushDeviceEndpoint, one.modality.crm.server.person.RemovePushDeviceEndpoint;

}