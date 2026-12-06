package one.modality.base.client.activity;

import dev.webfx.platform.util.function.Factory;
import dev.webfx.stack.orm.domainmodel.activity.domainpresentationlogic.impl.DomainPresentationLogicActivityImpl;

/**
 * @author Bruno Salmon
 */
public abstract class ModalityDomainPresentationLogicActivityBase<PM>
    extends DomainPresentationLogicActivityImpl<PM> {

    public ModalityDomainPresentationLogicActivityBase(Factory<PM> presentationModelFactory) {
        super(presentationModelFactory);
    }

    @Override
    protected void updateModelFromContextParameters() {
        super.updateModelFromContextParameters();
        /* Commented as ActivityState class has been removed from domain model
        Object activityStateId = getParameter("activityStateId");
        if (activityStateId != null)
            loadActivityState(activityStateId);
         */
    }

    /* Commented as ActivityState class has been removed from domain model
     private void loadActivityState(Object activityStateId) {
        // Loading the parameters from the requested activity state
        QueryService.executeQuery(DqlQueries.newQueryArgument(getDataSourceId(),
                "select parameters from ActivityState where id=$1", activityStateId))
            .onFailure(Console::error)
            .onSuccess(queryResult -> {
                // Parsing the read parameters (JSON string expected) into a JSON object
                ReadOnlyAstObject stateParameters = AST.parseObject(queryResult.getValue(0, 1), "json");
                // Merging these parameters into the context
                AstObject contextParams = (AstObject) getParams(); // not beautiful...
                AST.mergeInto(stateParameters, contextParams);
                // Updating the presentation model from the new context parameters
                updatePresentationModelFromContextParameters(getPresentationModel());
            });
    }
    */

}
