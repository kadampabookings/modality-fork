// File managed by WebFX (DO NOT EDIT MANUALLY)

/**
 * The actual server-side implementation of the embedded payment API, which decides which payment gateway to use and calls it.
 */
module modality.ecommerce.payment.server {

    // Direct dependencies modules
    requires modality.base.shared.entities;
    requires modality.ecommerce.document.service;
    requires modality.ecommerce.history.server;
    requires modality.ecommerce.payment;
    requires modality.ecommerce.payment.server.gateway;
    requires webfx.platform.ast;
    requires webfx.platform.async;
    requires webfx.platform.boot;
    requires webfx.platform.console;
    requires webfx.platform.scheduler;
    requires webfx.platform.service;
    requires webfx.platform.util;
    requires webfx.stack.com.bus.call;
    requires webfx.stack.db.query;
    requires webfx.stack.orm.datasourcemodel.service;
    requires webfx.stack.orm.entity;
    requires webfx.stack.session.state;
    requires webfx.stack.session.token;

    // Exported packages
    exports one.modality.ecommerce.payment.spi.impl.server;

    // Used services
    uses one.modality.ecommerce.payment.server.gateway.PaymentGateway;

    // Provided services
    provides dev.webfx.platform.boot.spi.ApplicationJob with one.modality.ecommerce.payment.spi.impl.server.UnknownPaymentOutcomeJob;
    provides dev.webfx.stack.com.bus.call.spi.BusCallEndpoint with one.modality.ecommerce.payment.spi.impl.server.CartPendingBookingsEndpoint;
    provides one.modality.ecommerce.payment.spi.PaymentServiceProvider with one.modality.ecommerce.payment.spi.impl.server.ServerPaymentServiceProvider;

}