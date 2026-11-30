// The call form of a previously compiled plugin: trailing parameters did not yet exist.
// Compile once to HBC and load these same bytes on both hosts from their dev bundle directory.
(function (kernel, services) {
    function check(actual, expected, name) {
        if (actual !== expected) throw new Error(name + ": expected " + expected + ", got " + actual);
    }
    check(kernel.addWithDefaults(5), 15, "omitted argument");
    check(kernel.addWithDefaults(5, undefined), 15, "explicit undefined");
    check(kernel.addWithDefaults(5, 0), 5, "explicit zero");
    check(kernel.greet(), "hello world!", "two omitted arguments");
    check(kernel.greet(""), "hello !", "explicit empty string");
    check(services.echoNullableText(null), null, "explicit null");
    var counter = kernel.rdmaZnew_Counter();
    check(counter.tag(), "n:1", "constructor and method defaults");
    check(counter.bump(5), 6, "method receiver default");
    var result = RDMA.registerContinuation(function (v) {
        check(v, 15, "suspend default");
        println("RETAINED_DEFAULTS: OK");
    }, function (e) { throw e; });
    kernel.rdmaZasync_computeSumDefault(result, 5);
    RDMA.registerComponent("fixture:defaults/main", "", function () {
        kernel.rdmaZwidget_TextWithDefault();
        kernel.rdmaZwidget_ColumnWithDefault();
        println("RETAINED_WIDGET: OK");
    }, "fixture:defaults");
})(RDMA_com_example_kernel_internal, RDMA_com_example_kernel_internal_services);
