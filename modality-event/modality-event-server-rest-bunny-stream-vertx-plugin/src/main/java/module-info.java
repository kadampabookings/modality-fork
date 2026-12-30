// File managed by WebFX (DO NOT EDIT MANUALLY)

module modality.event.server.rest.bunny.stream.vertx.plugin {

    // Direct dependencies modules
    requires io.vertx.core;
    requires io.vertx.web;
    requires modality.base.shared.entities;
    requires modality.crm.server.authn.gateway.shared;
    requires modality.crm.shared.authn;
    requires webfx.platform.ast;
    requires webfx.platform.async;
    requires webfx.platform.boot;
    requires webfx.platform.conf;
    requires webfx.platform.console;
    requires webfx.platform.fetch;
    requires webfx.platform.fetch.ast.json;
    requires webfx.platform.file.jre;
    requires webfx.platform.meta;
    requires webfx.platform.util;
    requires webfx.platform.util.http;
    requires webfx.platform.util.vertx;
    requires webfx.stack.cloud.image;
    requires webfx.stack.com.bus.call;
    requires webfx.stack.db.query;
    requires webfx.stack.db.submit;
    requires webfx.stack.orm.datasourcemodel.service;
    requires webfx.stack.orm.entity;
    requires webfx.stack.session.state;

    // Exported packages
    exports one.modality.event.server.rest.bunnyaudio;
    exports one.modality.event.server.rest.bunnyimage;
    exports one.modality.event.server.rest.bunnystream;
    exports one.modality.event.server.rest.festivalbanners;

    // Provided services
    provides dev.webfx.platform.boot.spi.ApplicationModuleBooter with one.modality.event.server.rest.bunnyaudio.BunnyAudioRestService, one.modality.event.server.rest.bunnyimage.BunnyImageRestService;
    provides dev.webfx.stack.com.bus.call.spi.BusCallEndpoint with one.modality.event.server.rest.bunnyaudio.DescribeAudioStorageEndpoint, one.modality.event.server.rest.bunnyaudio.SetAudioFolderEndpoint, one.modality.event.server.rest.bunnyaudio.PrepareAudioUploadsEndpoint, one.modality.event.server.rest.bunnyaudio.DeleteAudioRecordingEndpoint, one.modality.event.server.rest.bunnyaudio.CreateAudioFoldersEndpoint, one.modality.event.server.rest.bunnyimage.PrepareImageUploadEndpoint, one.modality.event.server.rest.bunnyimage.DeleteImageEndpoint, one.modality.event.server.rest.festivalbanners.LoadFestivalBannersEndpoint, one.modality.event.server.rest.festivalbanners.PreviewFestivalBannersEndpoint, one.modality.event.server.rest.festivalbanners.PublishFestivalBannersEndpoint, one.modality.event.server.rest.bunnystream.LoadVideoLibraryBillingEndpoint, one.modality.event.server.rest.bunnystream.LoadVideoLibraryEndpoint, one.modality.event.server.rest.bunnystream.InitVideoUploadEndpoint, one.modality.event.server.rest.bunnystream.LoadVideoUploadStatusEndpoint, one.modality.event.server.rest.bunnystream.AbortVideoUploadEndpoint, one.modality.event.server.rest.bunnystream.LoadVideoLibraryInfoEndpoint, one.modality.event.server.rest.bunnystream.LoadVideoLibraryVideosEndpoint, one.modality.event.server.rest.bunnystream.LoadVideoLibraryVideoEndpoint, one.modality.event.server.rest.bunnystream.DeleteVideoLibraryVideoEndpoint, one.modality.event.server.rest.bunnystream.LoadVideoDownloadUrlEndpoint;

}